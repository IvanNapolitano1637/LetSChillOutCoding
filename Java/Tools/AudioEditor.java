import java.awt.*;
import java.awt.datatransfer.DataFlavor;
import java.awt.event.*;
import java.awt.geom.Path2D;
import java.awt.image.BufferedImage;
import java.io.*;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.*;
import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.*;
import java.util.prefs.Preferences;
import java.util.stream.IntStream;
import javax.sound.sampled.*;
import javax.swing.*;
import javax.swing.Timer;
import javax.swing.border.AbstractBorder;
import javax.swing.border.Border;
import javax.swing.table.AbstractTableModel;

/**
 * Editor audio con interfaccia grafica, in un solo file e senza librerie Java esterne.
 * Avvio: java AudioEditor.java (Java 11 o successivo).
 * WAV, AIFF e AU funzionano da soli; per gli altri formati serve FFmpeg installato nel computer.
 */
public class AudioEditor extends JFrame {

	// ==================== Audio in memoria ====================

	private static final long serialVersionUID = -3778432939305672796L;

	/** Audio non compresso, immutabile: ogni modifica ne crea uno nuovo, così annullare è immediato. */
	static final class Audio {
		static final int BLOCK = 256;
		final float[][] ch;
		final int rate;
		final int length;
		private float[][] low, high, power;

		Audio(float[][] ch, int rate) {
			this.ch = ch;
			this.rate = rate;
			this.length = ch[0].length;
		}

		double seconds() {
			return (double)length/rate;
		}

		long bytes() {
			return 4L*length*ch.length;
		}

		/** Minimi e massimi a blocchi, per disegnare in fretta anche file lunghi. */
		synchronized Audio prepare() {
			if (low != null) {
				return this;
			}
			int blocks = (length + BLOCK - 1)/BLOCK;
			float[][] lo = new float[ch.length][blocks], hi = new float[ch.length][blocks], pw = new float[ch.length][blocks];
			for (int c = 0; c < ch.length; c++) {
				for (int b = 0; b < blocks; b++) {
					float mn = Float.MAX_VALUE, mx = -Float.MAX_VALUE, sum = 0;
					int from = b*BLOCK, e = Math.min(length, from + BLOCK);
					for (int i = from; i < e; i++) {
						sum += ch[c][i]*ch[c][i];
						mn = Math.min(mn, ch[c][i]);
						mx = Math.max(mx, ch[c][i]);
					}
					lo[c][b] = mn;
					hi[c][b] = mx;
					pw[c][b] = sum/(e - from);
				}
			}
			high = hi;
			power = pw;
			low = lo;
			return this;
		}

		/** Minimo, massimo e volume medio (valore efficace) di un tratto. */
		void range(int c, int from, int to, float[] out) {
			prepare();
			boolean coarse = to - from >= 2*BLOCK;
			float[] lo = coarse ? low[c] : ch[c], hi = coarse ? high[c] : ch[c];
			int s = coarse ? from/BLOCK : from, e = coarse ? to/BLOCK : to;
			float mn = Float.MAX_VALUE, mx = -Float.MAX_VALUE, sum = 0;
			int first = Math.max(0, s), last = Math.min(lo.length, Math.max(e, s + 1));
			for (int i = first; i < last; i++) {
				sum += coarse ? power[c][i] : lo[i]*lo[i];
				mn = Math.min(mn, lo[i]);
				mx = Math.max(mx, hi[i]);
			}
			out[0] = mn > mx ? 0 : mn;
			out[1] = mn > mx ? 0 : mx;
			out[2] = mn > mx ? 0 : (float)Math.sqrt(sum/(last - first));
		}
	}

	// ==================== Lavori lunghi: avanzamento e interruzione ====================

	static final class Job {
		static volatile boolean cancelled;
		static volatile double progress = -1;
		static volatile String note = "";
		static volatile Process process;

		static void check() {
			if (cancelled) {
				throw new CancellationException();
			}
		}

		static void step(double value) {
			check();
			progress = value;
		}

		static void cancel() {
			cancelled = true;
			Process p = process;
			if (p != null) {
				p.destroyForcibly();
			}
		}
	}

	// ==================== Elaborazione del suono ====================

	static final class Dsp {
		static final int ZEROS = 28, PHASES = 256;

		/** Filtro passa-basso (sinc con finestra di Kaiser) già calcolato per 256 posizioni tra un campione e l'altro. */
		static float[][] filters(double cut, int half) {
			float[][] rows = new float[PHASES + 1][2*half];
			IntStream.rangeClosed(0, PHASES).parallel().forEach(p -> {
				for (int k = 0; k < 2*half; k++) {
					double x = (k - half + 1 - (double)p/PHASES)*cut, r = x/ZEROS;
					double sinc = Math.abs(x) < 1e-9 ? 1 : Math.sin(Math.PI*x)/(Math.PI*x);
					rows[p][k] = r*r >= 1 ? 0 : (float)(cut*sinc*bessel(9*Math.sqrt(1 - r*r))/bessel(9));
				}
			});
			return rows;
		}

		static float dot(float[] x, int at, float[] h, float[] g, float t) {
			float a0 = 0, a1 = 0, b0 = 0, b1 = 0;
			for (int k = Math.max(0, -at)&~1, e = Math.min(h.length, x.length - at) - 1; k < e; k += 2) {
				float u = at + k < 0 ? 0 : x[at + k], v = x[at + k + 1];
				a0 += u*h[k];
				a1 += v*h[k + 1];
				b0 += u*g[k];
				b1 += v*g[k + 1];
			}
			return (a0 + a1)*(1 - t) + (b0 + b1)*t;
		}

		static double bessel(double x) {
			double sum = 1, term = 1;
			for (int k = 1; k < 40; k++) {
				term *= x*x/(4.0*k*k);
				sum += term;
			}
			return sum;
		}

		static Audio map(Audio a, UnaryOperator<float[]> f) {
			float[][] out = new float[a.ch.length][];
			for (int c = 0; c < out.length; c++) {
				Job.check();
				out[c] = f.apply(a.ch[c]);
			}
			return new Audio(out, a.rate);
		}

		static Audio slice(Audio a, int from, int to) {
			return map(a, x -> Arrays.copyOfRange(x, from, to));
		}

		static Audio silence(int length, int rate, int channels) {
			return new Audio(new float[channels][length], rate);
		}

		/** Sostituisce il tratto [from, to) con piece: serve anche per eliminare e per inserire. */
		static Audio replace(Audio a, int from, int to, Audio piece) {
			Audio p = conform(piece, a.rate, a.ch.length);
			long total = (long)a.length - (to - from) + p.length;
			checkLength(total);
			float[][] out = new float[a.ch.length][];
			for (int c = 0; c < out.length; c++) {
				float[] y = new float[(int)total];
				System.arraycopy(a.ch[c], 0, y, 0, from);
				System.arraycopy(p.ch[c], 0, y, from, p.length);
				System.arraycopy(a.ch[c], to, y, from + p.length, a.length - to);
				smooth(y, from, a.rate/400);
				if (p.length > 0) {
					smooth(y, from + p.length, a.rate/400);
				}
				out[c] = y;
			}
			return new Audio(out, a.rate);
		}

		static void checkLength(long samples) {
			if (samples > Integer.MAX_VALUE - 16) {
				throw new IllegalArgumentException("Il risultato sarebbe troppo lungo (oltre 12 ore).");
			}
		}

		/** Toglie lo scatto che si sentirebbe nel punto in cui due tratti vengono accostati. */
		static void smooth(float[] x, int joint, int n) {
			if (joint <= 0 || joint >= x.length) {
				return;
			}
			float d = (x[joint] - x[joint - 1])/2;
			for (int i = 0; i < n; i++) {
				float g = d*(n - i)/n;
				if (joint - 1 - i >= 0) {
					x[joint - 1 - i] += g;
				}
				if (joint + i < x.length) {
					x[joint + i] -= g;
				}
			}
		}

		/** Legge l'audio a passo "ratio": 2 = doppia velocità e frequenze raddoppiate. */
		static Audio resample(Audio a, double ratio) {
			if (Math.abs(ratio - 1) < 1e-9 || a.length == 0) {
				return a;
			}
			long wanted = Math.max(1, Math.round(a.length/ratio));
			checkLength(wanted);
			int n = (int)wanted, size = 16384, blocks = (n + size - 1)/size;
			double cut = ratio > 1 ? 0.95/ratio : 0.97;
			int half = (int)Math.ceil(ZEROS/cut) + 1;
			float[][] h = filters(cut, half);
			float[][] out = new float[a.ch.length][n];
			LongAdder done = new LongAdder();
			IntStream.range(0, blocks*out.length).parallel().forEach(job -> {
				float[] x = a.ch[job/blocks], y = out[job/blocks];
				int first = job%blocks*size;
				for (int i = first, last = Math.min(n, first + size); i < last; i++) {
					double pos = i*ratio, phase = (pos - Math.floor(pos))*PHASES;
					int row = Math.min(PHASES - 1, (int)phase);
					y[i] = dot(x, (int)pos - half + 1, h[row], h[row + 1], (float)(phase - row));
				}
				done.increment();
				Job.step(done.doubleValue()/(blocks*out.length));
			});
			return new Audio(out, a.rate);
		}

		/** Cambia la durata senza cambiare le frequenze (WSOLA: sovrappone finestre scelte per somiglianza). */
		static Audio stretch(Audio a, double speed, boolean music) {
			if (Math.abs(speed - 1) < 1e-9 || a.length == 0) {
				return a;
			}
			long wanted = Math.max(1, Math.round(a.length/speed));
			checkLength(wanted);
			int n = (int)wanted, hop = Math.max(16, (int)(a.rate*(music ? 0.045 : 0.022))), win = 2*hop;
			int seek = (int)(a.rate*(music ? 0.018 : 0.011));
			float[] w = new float[win];
			for (int i = 0; i < win; i++) {
				w[i] = (float)(0.5 - 0.5*Math.cos(Math.PI*i/hop));
			}
			float[] mono = toMono(a.ch);
			float[][] out = new float[a.ch.length][n];
			int maxPos = Math.max(0, a.length - win), pos = 0;
			for (int k = 0; (long)k*hop < n; k++) {
				if (k > 0) {
					int nominal = (int)Math.round((k + 1.0)*hop*speed - hop);
					pos = bestMatch(mono, pos + hop, clamp(nominal - seek, 0, maxPos), clamp(nominal + seek, 0, maxPos), hop);
				}
				int at = k*hop;
				for (int c = 0; c < out.length; c++) {
					float[] x = a.ch[c], y = out[c];
					for (int i = 0, e = Math.min(win, Math.min(n - at, x.length - pos)); i < e; i++) {
						y[at + i] += x[pos + i]*(k == 0 && i < hop ? 1 : w[i]);
					}
				}
				if (k%64 == 0) {
					Job.step((double)at/n);
				}
			}
			return new Audio(out, a.rate);
		}

		static int bestMatch(float[] x, int target, int from, int to, int n) {
			int len = Math.min(n, x.length - Math.max(target, to));
			if (len < 16) {
				return clamp(target, from, to);
			}
			int best = search(x, target, from, to, len, 4, 4);
			return search(x, target, Math.max(from, best - 3), Math.min(to, best + 3), len, 1, 2);
		}

		static int search(float[] x, int target, int from, int to, int len, int step, int stride) {
			int best = from;
			double top = Double.NEGATIVE_INFINITY;
			for (int p = from; p <= to; p += step) {
				float dot = 0, energy = 1e-9f;
				for (int i = 0; i < len; i += stride) {
					float v = x[p + i];
					dot += v*x[target + i];
					energy += v*v;
				}
				double score = dot/Math.sqrt(energy);
				if (score > top) {
					top = score;
					best = p;
				}
			}
			return best;
		}

		static Audio changeSpeed(Audio a, double speed, boolean keepPitch, boolean music) {
			return keepPitch ? stretch(a, speed, music) : resample(a, speed);
		}

		/** Alza o abbassa la tonalità lasciando la stessa durata. */
		static Audio changePitch(Audio a, double semitones, boolean music) {
			double ratio = Math.pow(2, semitones/12);
			Audio b = resample(stretch(a, 1/ratio, music), ratio);
			return b.length == a.length ? b : map(b, x -> Arrays.copyOf(x, a.length));
		}

		static float[] toMono(float[][] ch) {
			if (ch.length == 1) {
				return ch[0];
			}
			float[] m = new float[ch[0].length];
			for (float[] x : ch) {
				for (int i = 0; i < m.length; i++) {
					m[i] += x[i]/ch.length;
				}
			}
			return m;
		}

		/** Porta l'audio alla frequenza di campionamento e al numero di canali richiesti (1 o 2). */
		static Audio conform(Audio a, int rate, int channels) {
			float[][] ch = a.ch;
			if (channels == 1 && ch.length > 1) {
				ch = new float[][] {toMono(ch)};
			}
			Audio b = new Audio(ch, a.rate);
			b = a.rate == rate ? b : new Audio(resample(b, (double)a.rate/rate).ch, rate);
			return channels == 2 && b.ch.length == 1 ? new Audio(new float[][] {b.ch[0], b.ch[0]}, rate) : b;
		}

		static float peak(Audio a) {
			float p = 0;
			for (float[] x : a.ch) {
				for (float v : x) {
					p = Math.max(p, Math.abs(v));
				}
			}
			return p;
		}

		static Audio gain(Audio a, double factor) {
			float g = (float)factor;
			return map(a, x -> {
				float[] y = new float[x.length];
				for (int i = 0; i < y.length; i++) {
					y[i] = x[i]*g;
				}
				return y;
			});
		}

		static Audio normalize(Audio a, double db) {
			float p = peak(a);
			return p < 1e-7f ? a : gain(a, toFactor(db)/p);
		}

		static Audio limit(Audio a) {
			return peak(a) > 1 ? normalize(a, -0.1) : a;
		}

		static double toFactor(double db) {
			return Math.pow(10, db/20);
		}

		static Audio fade(Audio a, int in, int out) {
			return map(a, x -> {
				float[] y = x.clone();
				for (int i = 0; i < Math.min(in, y.length); i++) {
					y[i] *= (float)(0.5 - 0.5*Math.cos(Math.PI*i/in));
				}
				for (int i = 0; i < Math.min(out, y.length); i++) {
					y[y.length - 1 - i] *= (float)(0.5 - 0.5*Math.cos(Math.PI*i/out));
				}
				return y;
			});
		}

		static Audio reverse(Audio a) {
			return map(a, x -> {
				float[] y = new float[x.length];
				for (int i = 0; i < y.length; i++) {
					y[i] = x[x.length - 1 - i];
				}
				return y;
			});
		}

		static Audio trimSilence(Audio a, double db) {
			float limit = (float)toFactor(db);
			int first = a.length, last = -1;
			for (float[] x : a.ch) {
				int i = 0, j = x.length - 1;
				while (i < x.length && Math.abs(x[i]) < limit) {
					i++;
				}
				while (j >= 0 && Math.abs(x[j]) < limit) {
					j--;
				}
				first = Math.min(first, i);
				last = Math.max(last, j);
			}
			int margin = a.rate/20;
			return last < first ? a : slice(a, Math.max(0, first - margin), Math.min(a.length, last + 1 + margin));
		}

		/** Mette gli audio uno dopo l'altro. gap positivo = pausa, negativo = dissolvenza incrociata (secondi). */
		static Audio join(List<Audio> list, double gap) {
			int rate = list.stream().mapToInt(a -> a.rate).max().getAsInt();
			int channels = list.stream().mapToInt(a -> a.ch.length).max().getAsInt();
			List<Audio> parts = new ArrayList<>();
			for (Audio a : list) {
				parts.add(conform(a, rate, channels));
			}
			int size = parts.size(), wanted = (int)Math.round(Math.abs(gap)*rate);
			int[] cross = new int[size], start = new int[size];
			long end = parts.get(0).length;
			for (int i = 1; i < size; i++) {
				cross[i] = gap < 0 ? Math.min(wanted, Math.min(parts.get(i - 1).length, parts.get(i).length)/2) : 0;
				long s = gap < 0 ? end - cross[i] : end + wanted;
				checkLength(s + parts.get(i).length);
				start[i] = (int)s;
				end = s + parts.get(i).length;
			}
			float[][] out = new float[channels][(int)end];
			for (int p = 0; p < size; p++) {
				Job.step((double)p/size);
				int in = cross[p], fo = p + 1 < size ? cross[p + 1] : 0, len = parts.get(p).length;
				for (int c = 0; c < channels; c++) {
					float[] x = parts.get(p).ch[c];
					for (int i = 0; i < len; i++) {
						double g = i < in ? Math.sin(Math.PI/2*i/in) : 1;
						g *= len - 1 - i < fo ? Math.sin(Math.PI/2*(len - 1 - i)/fo) : 1;
						out[c][start[p] + i] += (float)(x[i]*g);
					}
				}
			}
			return new Audio(out, rate);
		}

		/** Fa suonare gli audio insieme, ciascuno a partire dal proprio istante (secondi). */
		static Audio mix(List<Audio> list, double[] starts) {
			int rate = list.stream().mapToInt(a -> a.rate).max().getAsInt();
			int channels = list.stream().mapToInt(a -> a.ch.length).max().getAsInt();
			long end = 0;
			List<Audio> parts = new ArrayList<>();
			for (int p = 0; p < list.size(); p++) {
				parts.add(conform(list.get(p), rate, channels));
				end = Math.max(end, Math.round(starts[p]*rate) + parts.get(p).length);
			}
			checkLength(end);
			float[][] out = new float[channels][(int)end];
			for (int p = 0; p < parts.size(); p++) {
				Job.step((double)p/parts.size());
				int at = (int)Math.round(starts[p]*rate);
				for (int c = 0; c < channels; c++) {
					float[] x = parts.get(p).ch[c];
					for (int i = 0; i < x.length; i++) {
						out[c][at + i] += x[i];
					}
				}
			}
			return new Audio(out, rate);
		}
	}

	static int clamp(int v, int lo, int hi) {
		return Math.max(lo, Math.min(hi, v));
	}

	// ==================== Formati ====================

	static final class Format {
		static final int[] MPEG_RATES = {32000, 44100, 48000};
		static final Format[] ALL = {
			new Format("MP3", "mp3", "mp3", false, new int[] {8000, 11025, 12000, 16000, 22050, 24000, 32000, 44100, 48000}, "libmp3lame"),
			new Format("WAV (non compresso)", "wav", "wav", true, null, "pcm"),
			new Format("FLAC (senza perdita)", "flac", "flac", true, null, "flac"),
			new Format("M4A (AAC)", "m4a", "ipod", false, new int[] {16000, 22050, 24000, 32000, 44100, 48000, 96000}, "aac"),
			new Format("M4A (Apple Lossless)", "m4a", "ipod", true, null, "alac"),
			new Format("OGG (Vorbis)", "ogg", "ogg", false, new int[] {16000, 22050, 32000, 44100, 48000, 96000}, "libvorbis"),
			new Format("OPUS", "opus", "opus", false, new int[] {8000, 12000, 16000, 24000, 48000}, "libopus"),
			new Format("WMA", "wma", "asf", false, new int[] {22050, 32000, 44100, 48000}, "wmav2"),
			new Format("AAC", "aac", "adts", false, new int[] {16000, 22050, 24000, 32000, 44100, 48000, 96000}, "aac"),
			new Format("AIFF (non compresso)", "aiff", "aiff", true, null, "pcm"),
			new Format("AU (non compresso)", "au", "au", true, null, "pcm"),
			new Format("AC3", "ac3", "ac3", false, MPEG_RATES, "ac3"),
			new Format("MP2", "mp2", "mp2", false, MPEG_RATES, "mp2")
		};
		final String name, ext, muxer, codec;
		final boolean lossless;
		final int[] rates;

		Format(String name, String ext, String muxer, boolean lossless, int[] rates, String codec) {
			this.name = name;
			this.ext = ext;
			this.muxer = muxer;
			this.lossless = lossless;
			this.rates = rates;
			this.codec = codec;
		}

		boolean isNative() {
			return codec.equals("pcm");
		}

		/** La frequenza ammessa dal formato più vicina, senza scendere se possibile. */
		int fitRate(int rate) {
			if (rates == null) {
				return rate;
			}
			for (int r : rates) {
				if (r >= rate) {
					return r;
				}
			}
			return rates[rates.length - 1];
		}

		List<String> codecArgs(Options o, int channels) {
			switch (codec) {
				case "pcm":
					return Arrays.asList("-c:a", "pcm_s" + o.bits + (ext.equals("wav") ? "le" : "be"));
				case "flac":
					return Arrays.asList("-c:a", "flac", "-sample_fmt", o.bits == 24 ? "s32" : "s16");
				case "alac":
					return Arrays.asList("-c:a", "alac", "-sample_fmt", o.bits == 24 ? "s32p" : "s16p");
				case "libvorbis":
					int q = o.kbps <= 64 ? 0 : o.kbps <= 96 ? 2 : o.kbps <= 128 ? 4 : o.kbps <= 160 ? 5 : o.kbps <= 192 ? 6 : o.kbps <= 256 ? 8 : 9;
					return Arrays.asList("-c:a", "libvorbis", "-q:a", String.valueOf(q));
				case "libopus":
					return Arrays.asList("-c:a", "libopus", "-b:a", Math.min(o.kbps, 256*channels) + "k");
				default:
					return Arrays.asList("-c:a", codec, "-b:a", o.kbps + "k");
			}
		}

		@Override
		public String toString() {
			return name;
		}
	}

	/** Scelte di salvataggio; rate e channels a 0 significano "come l'originale". */
	static final class Options {
		Format format = Format.ALL[0];
		int kbps = 192, bits = 16, rate = 0, channels = 0;
	}

	// ==================== Lettura e scrittura dei file ====================

	static final class AudioIo {
		static final Preferences PREFS = Preferences.userRoot().node("audioeditor");
		static String ffmpeg = findFfmpeg();

		static String findFfmpeg() {
			String exe = System.getProperty("os.name").startsWith("Windows") ? "ffmpeg.exe" : "ffmpeg";
			String local = String.valueOf(System.getenv("LOCALAPPDATA"));
			String[] places = {
				PREFS.get("ffmpeg", ""), exe, new File(exe).getAbsolutePath(), new File("bin", exe).getAbsolutePath(),
				local + "\\Microsoft\\WinGet\\Links\\" + exe, "C:\\ffmpeg\\bin\\" + exe, "C:\\Program Files\\ffmpeg\\bin\\" + exe,
				"C:\\ProgramData\\chocolatey\\bin\\" + exe, "/opt/homebrew/bin/ffmpeg", "/usr/local/bin/ffmpeg", "/usr/bin/ffmpeg"
			};
			for (String p : places) {
				if (!p.isEmpty() && works(p)) {
					return p;
				}
			}
			return null;
		}

		static boolean works(String path) {
			try {
				Process p = new ProcessBuilder(path, "-hide_banner", "-version").redirectErrorStream(true).start();
				p.getOutputStream().close();
				String text = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
				return p.waitFor() == 0 && text.contains("ffmpeg version");
			} catch (IOException | InterruptedException e) {
				return false;
			}
		}

		static final class NoFfmpeg extends IOException {
			private static final long serialVersionUID = 2373305302603654416L;

			NoFfmpeg(String message) {
				super(message);
			}
		}

		static Audio load(File f) throws Exception {
			if (!f.isFile()) {
				throw new IOException("File non trovato: " + f);
			}
			Audio a;
			if (ffmpeg != null) {
				a = decode(f);
			} else {
				try {
					a = loadNative(f);
				} catch (UnsupportedAudioFileException e) {
					throw new NoFfmpeg("Per aprire \"" + f.getName() + "\" serve FFmpeg.");
				}
			}
			if (a.length == 0) {
				throw new IOException("\"" + f.getName() + "\" non contiene audio.");
			}
			return a;
		}

		static Audio decode(File f) throws Exception {
			List<String> cmd = Arrays.asList(ffmpeg, "-nostdin", "-v", "error", "-i", f.getAbsolutePath(), "-map", "0:a:0", "-af", "aformat=channel_layouts=mono|stereo", "-c:a", "pcm_f32le", "-f", "wav", "-");
			Process p = new ProcessBuilder(cmd).start();
			Job.process = p;
			StringBuffer errors = new StringBuffer();
			Thread reader = drain(p.getErrorStream(), errors);
			try {
				p.getOutputStream().close();
				Audio a = readWav(new DataInputStream(new BufferedInputStream(p.getInputStream(), 1<<18)));
				p.waitFor();
				reader.join();
				return a;
			} catch (EOFException e) {
				Job.check();
				reader.join(2000);
				throw new IOException("Non riesco a leggere l'audio di \"" + f.getName() + "\".\n" + shorten(errors));
			} finally {
				p.destroyForcibly();
				Job.process = null;
			}
		}

		/** Legge il WAV in virgola mobile che FFmpeg scrive sulla propria uscita. */
		static Audio readWav(DataInputStream in) throws IOException {
			byte[] head = new byte[12];
			in.readFully(head);
			int channels = 0, rate = 0;
			while (true) {
				byte[] h = new byte[8];
				in.readFully(h);
				String id = new String(h, 0, 4, StandardCharsets.ISO_8859_1);
				int size = ByteBuffer.wrap(h).order(ByteOrder.LITTLE_ENDIAN).getInt(4);
				if (id.equals("data")) {
					break;
				}
				byte[] body = new byte[size + (size&1)];
				in.readFully(body);
				if (id.equals("fmt ")) {
					ByteBuffer b = ByteBuffer.wrap(body).order(ByteOrder.LITTLE_ENDIAN);
					channels = b.getShort(2);
					rate = b.getInt(4);
				}
			}
			AudioFormat format = new AudioFormat(AudioFormat.Encoding.PCM_FLOAT, rate, 32, channels, 4*channels, rate, false);
			return readSamples(in, format);
		}

		static Audio loadNative(File f) throws Exception {
			try (AudioInputStream in = AudioSystem.getAudioInputStream(f)) {
				AudioFormat fmt = in.getFormat();
				AudioFormat.Encoding e = fmt.getEncoding();
				if (e == AudioFormat.Encoding.ALAW || e == AudioFormat.Encoding.ULAW) {
					AudioFormat pcm = new AudioFormat(fmt.getSampleRate(), 16, fmt.getChannels(), true, false);
					return readSamples(AudioSystem.getAudioInputStream(pcm, in), pcm);
				}
				return readSamples(in, fmt);
			}
		}

		static Audio readSamples(InputStream in, AudioFormat fmt) throws IOException {
			int channels = fmt.getChannels(), bytes = fmt.getSampleSizeInBits()/8, frame = channels*bytes, chunk = 1<<18;
			int outs = Math.min(2, channels);
			boolean real = fmt.getEncoding() == AudioFormat.Encoding.PCM_FLOAT;
			int offset = fmt.getEncoding() == AudioFormat.Encoding.PCM_UNSIGNED ? 128 : 0;
			List<float[][]> chunks = new ArrayList<>();
			byte[] buf = new byte[chunk*frame];
			long total = 0;
			int got;
			while ((got = in.readNBytes(buf, 0, buf.length)/frame) > 0) {
				Job.check();
				ByteBuffer b = ByteBuffer.wrap(buf).order(fmt.isBigEndian() ? ByteOrder.BIG_ENDIAN : ByteOrder.LITTLE_ENDIAN);
				float[][] part = new float[outs][got];
				for (int i = 0; i < got; i++) {
					for (int c = 0; c < channels; c++) {
						int at = (i*channels + c)*bytes;
						float v;
						if (real) {
							v = bytes == 8 ? (float)b.getDouble(at) : b.getFloat(at);
						} else if (bytes == 1) {
							v = offset > 0 ? ((buf[at]&255) - 128)/128f : buf[at]/128f;
						} else if (bytes == 2) {
							v = b.getShort(at)/32768f;
						} else if (bytes == 3) {
							int hi = fmt.isBigEndian() ? buf[at] : buf[at + 2], lo = fmt.isBigEndian() ? buf[at + 2] : buf[at];
							v = (hi<<16|(buf[at + 1]&255)<<8|lo&255)/8388608f;
						} else {
							v = b.getInt(at)/2147483648f;
						}
						part[c%outs][i] += channels > 2 ? v/((channels + 1)/2) : v;
					}
				}
				chunks.add(part);
				total += got;
				Dsp.checkLength(total);
			}
			float[][] out = new float[outs][];
			for (int c = 0; c < outs; c++) {
				out[c] = new float[(int)total];
				int at = 0;
				for (float[][] part : chunks) {
					System.arraycopy(part[c], 0, out[c], at, part[c].length);
					at += part[c].length;
					part[c] = null;
				}
			}
			return new Audio(out, Math.round(fmt.getSampleRate()));
		}

		static Thread drain(InputStream in, StringBuffer into) {
			Thread t = new Thread(() -> {
				try (BufferedReader r = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
					for (String line = r.readLine(); line != null; line = r.readLine()) {
						if (into.length() < 4000) {
							into.append(line).append('\n');
						}
					}
				} catch (IOException e) {
					// il processo è terminato: non c'è altro da leggere
				}
			});
			t.setDaemon(true);
			t.start();
			return t;
		}

		static String shorten(StringBuffer s) {
			return s.length() > 600 ? s.substring(0, 600) + "…" : s.toString();
		}

		/** Salva passando da un file temporaneo, così un errore non rovina mai un file già esistente. */
		static void save(Audio source, File target, Options o, File tags) throws Exception {
			int rate = o.format.fitRate(o.rate > 0 ? o.rate : source.rate);
			int channels = o.channels > 0 ? o.channels : source.ch.length;
			Audio a = Dsp.conform(source, rate, channels);
			File folder = target.getAbsoluteFile().getParentFile();
			File temp = File.createTempFile("audio", "." + o.format.ext, folder);
			try {
				if (ffmpeg != null) {
					try {
						encode(a, temp, o, tags);
					} catch (IOException e) {
						Job.check();
						if (tags == null) {
							throw e;
						}
						encode(a, temp, o, null);
					}
				} else if (o.format.isNative()) {
					writeNative(a, temp, o);
				} else {
					throw new NoFfmpeg("Per salvare in " + o.format.name + " serve FFmpeg.");
				}
				Files.move(temp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING);
			} finally {
				temp.delete();
			}
		}

		static void encode(Audio a, File target, Options o, File tags) throws Exception {
			List<String> cmd = new ArrayList<>(Arrays.asList(ffmpeg, "-y", "-nostdin", "-v", "error", "-f", "f32le", "-ar", "" + a.rate, "-ac", "" + a.ch.length, "-i", "pipe:0"));
			if (tags != null && tags.isFile()) {
				boolean ogg = tags.getName().toLowerCase().matches(".*\\.(ogg|oga|opus)");
				cmd.addAll(Arrays.asList("-i", tags.getAbsolutePath(), "-map", "0:a", "-map_metadata", ogg ? "1:s:a:0" : "1", "-map_chapters", "-1"));
			}
			cmd.addAll(o.format.codecArgs(o, a.ch.length));
			cmd.addAll(o.format.ext.equals("wav") ? Arrays.asList("-rf64", "auto") : Arrays.asList());
			cmd.addAll(Arrays.asList("-f", o.format.muxer, target.getAbsolutePath()));
			Process p = new ProcessBuilder(cmd).start();
			Job.process = p;
			StringBuffer errors = new StringBuffer();
			Thread out = drain(p.getInputStream(), new StringBuffer()), err = drain(p.getErrorStream(), errors);
			boolean broken = false;
			try {
				try (OutputStream pipe = p.getOutputStream()) {
					int size = 65536;
					ByteBuffer b = ByteBuffer.allocate(size*4*a.ch.length).order(ByteOrder.LITTLE_ENDIAN);
					for (int i = 0; i < a.length; i += size) {
						b.clear();
						for (int k = i, e = Math.min(a.length, i + size); k < e; k++) {
							for (float[] x : a.ch) {
								b.putFloat(x[k]);
							}
						}
						pipe.write(b.array(), 0, b.position());
						Job.step((double)i/a.length);
					}
				} catch (IOException e) {
					broken = true;
				}
				int code = p.waitFor();
				out.join();
				err.join();
				Job.check();
				if (code != 0 || broken) {
					throw new IOException("FFmpeg non è riuscito a creare il file " + o.format.name + ".\n" + shorten(errors));
				}
			} finally {
				p.destroyForcibly();
				Job.process = null;
			}
		}

		static void writeNative(Audio a, File target, Options o) throws IOException {
			boolean big = !o.format.ext.equals("wav");
			int bytes = o.bits/8, frame = bytes*a.ch.length;
			if ((long)a.length*frame > Integer.MAX_VALUE - 1000) {
				throw new NoFfmpeg("Il file supererebbe i 2 GB: per salvarlo serve FFmpeg.");
			}
			AudioFormat fmt = new AudioFormat(a.rate, o.bits, a.ch.length, true, big);
			InputStream pcm = new InputStream() {
				int at = 0;

				@Override
				public int read() {
					throw new UnsupportedOperationException();
				}

				@Override
				public int read(byte[] b, int off, int len) {
					int n = Math.min(len/frame, a.length - at);
					if (n <= 0) {
						return -1;
					}
					Job.step((double)at/a.length);
					double full = (1L<<o.bits - 1) - 1;
					int w = off;
					for (int i = 0; i < n; i++, at++) {
						for (float[] x : a.ch) {
							int v = (int)Math.round(Math.max(-1, Math.min(1, x[at]))*full);
							for (int k = 0; k < bytes; k++) {
								b[w++] = (byte)(v>>8*(big ? bytes - 1 - k : k));
							}
						}
					}
					return n*frame;
				}
			};
			AudioFileFormat.Type type = o.format.ext.equals("wav") ? AudioFileFormat.Type.WAVE : o.format.ext.equals("au") ? AudioFileFormat.Type.AU : AudioFileFormat.Type.AIFF;
			AudioSystem.write(new AudioInputStream(pcm, fmt, a.length), type, target);
		}
	}

	// ==================== Riproduzione ====================

	static final class Player {
		private Thread thread;
		private volatile boolean running;
		volatile boolean loop;
		volatile int position;

		boolean isPlaying() {
			return running;
		}

		/** Suona da "from" a "end"; se la ripetizione è attiva riparte da "loopStart". */
		void play(Audio a, int from, int loopStart, int end, Runnable onEnd) throws Exception {
			stop();
			AudioFormat same = new AudioFormat(a.rate, 16, a.ch.length, true, false);
			AudioFormat fmt = AudioSystem.isLineSupported(new DataLine.Info(SourceDataLine.class, same)) ? same : new AudioFormat(44100, 16, a.ch.length, true, false);
			SourceDataLine line = AudioSystem.getSourceDataLine(fmt);
			line.open(fmt, (int)(fmt.getFrameRate()/8)*fmt.getFrameSize());
			line.start();
			double step = a.rate/(double)fmt.getSampleRate();
			position = from;
			running = true;
			thread = new Thread(() -> run(a, line, step, from, loopStart, end, onEnd), "player");
			thread.setDaemon(true);
			thread.start();
		}

		private void run(Audio a, SourceDataLine line, double step, int from, int loopStart, int end, Runnable onEnd) {
			int channels = a.ch.length, size = 1024;
			byte[] buf = new byte[size*2*channels];
			double pos = from;
			while (running) {
				int n = 0;
				while (n < size) {
					if (pos >= end) {
						if (!loop || end <= loopStart) {
							break;
						}
						pos = loopStart + (pos - end)%(end - loopStart);
					}
					int i = (int)pos;
					float t = (float)(pos - i);
					for (int c = 0; c < channels; c++) {
						float x = a.ch[c][i], y = i + 1 < end ? a.ch[c][i + 1] : x;
						int v = Math.round(Math.max(-1, Math.min(1, x + (y - x)*t))*32767);
						int at = (n*channels + c)*2;
						buf[at] = (byte)v;
						buf[at + 1] = (byte)(v>>8);
					}
					pos += step;
					n++;
				}
				if (n == 0) {
					break;
				}
				line.write(buf, 0, n*2*channels);
				locate(line, step, from, loopStart, end);
			}
			if (running) {
				Thread waiter = new Thread(line::drain);
				waiter.setDaemon(true);
				waiter.start();
				while (running && waiter.isAlive()) {
					locate(line, step, from, loopStart, end);
					try {
						Thread.sleep(15);
					} catch (InterruptedException e) {
						break;
					}
				}
			}
			line.stop();
			line.flush();
			line.close();
			if (running) {
				running = false;
				SwingUtilities.invokeLater(onEnd);
			}
		}

		private void locate(SourceDataLine line, double step, int from, int loopStart, int end) {
			long played = (long)(line.getLongFramePosition()*step), first = end - from;
			position = (int)(played < first ? from + played : loop && end > loopStart ? loopStart + (played - first)%(end - loopStart) : end);
		}

		void stop() {
			Thread t = thread;
			running = false;
			if (t != null) {
				try {
					t.join(1000);
				} catch (InterruptedException e) {
					Thread.currentThread().interrupt();
				}
				thread = null;
			}
		}
	}

	// ==================== Un audio aperto, con la sua cronologia ====================

	static final class State {
		final Audio audio;
		final int start, end;

		State(Audio audio, int start, int end) {
			this.audio = audio;
			this.start = start;
			this.end = end;
		}
	}

	static final class Clip {
		String name;
		File source;
		Audio audio;
		int start, end;
		double viewStart, perPixel;
		boolean dirty;
		final Deque<State> undo = new ArrayDeque<>(), redo = new ArrayDeque<>();

		Clip(String name, File source, Audio audio, boolean dirty) {
			this.name = name;
			this.source = source;
			this.audio = audio;
			this.dirty = dirty;
		}

		boolean hasSelection() {
			return end > start;
		}

		int from() {
			return hasSelection() ? start : 0;
		}

		int to() {
			return hasSelection() ? end : audio.length;
		}

		void restore(Deque<State> source, Deque<State> other) {
			if (!source.isEmpty()) {
				other.push(new State(audio, start, end));
				State s = source.pop();
				audio = s.audio;
				start = s.start;
				end = s.end;
				dirty = true;
			}
		}

		@Override
		public String toString() {
			return (dirty ? "* " : "") + name;
		}
	}

	// ==================== Forma d'onda ====================

	static final Color BACK = new Color(0x0F171E), LANE = new Color(0x141F28), PANEL = new Color(0x18242E), CARD = new Color(0x1E2C38), RAISED = new Color(0x2A3C4B),
		BORDER = new Color(0x34495A), GRID = new Color(0x233441), WAVE = new Color(0x2E8F83), WAVE_CORE = new Color(0x6FE0CC), SELECTED = new Color(0xB9782A),
		SELECTED_CORE = new Color(0xFFC878), EDGE = new Color(0xFFB454), ACCENT = new Color(0x5BD0BC), TEXT = new Color(0xE4EDF3), MUTED = new Color(0x94A9B8), HEAD = new Color(0xFF6B5E);

	final class WavePanel extends JPanel {
		private static final long serialVersionUID = 5258206698957735450L;
		static final int RULER = 24;
		private int anchor = -1;

		WavePanel() {
			setBackground(BACK);
			setPreferredSize(new Dimension(700, 300));
			setMinimumSize(new Dimension(300, 140));
			MouseAdapter mouse = new MouseAdapter() {
				@Override
				public void mousePressed(MouseEvent e) {
					if (clip == null || !SwingUtilities.isLeftMouseButton(e)) {
						return;
					}
					requestFocusInWindow();
					int s = sampleAt(e.getX());
					boolean sel = clip.hasSelection();
					if (sel && Math.abs(e.getX() - xOf(clip.start)) <= 5) {
						anchor = clip.end;
					} else if (sel && Math.abs(e.getX() - xOf(clip.end)) <= 5) {
						anchor = clip.start;
					} else if (e.isShiftDown()) {
						anchor = sel && s < clip.start ? clip.end : clip.start;
						select(Math.min(anchor, s), Math.max(anchor, s));
					} else {
						anchor = s;
						select(s, s);
					}
				}

				@Override
				public void mouseDragged(MouseEvent e) {
					if (clip != null && anchor >= 0) {
						scrollView(e.getX() < 0 ? e.getX() : Math.max(0, e.getX() - getWidth()));
						int s = sampleAt(e.getX());
						select(Math.min(anchor, s), Math.max(anchor, s));
					}
				}

				@Override
				public void mouseReleased(MouseEvent e) {
					anchor = -1;
				}

				@Override
				public void mouseClicked(MouseEvent e) {
					if (clip != null && e.getClickCount() == 2) {
						select(0, clip.audio.length);
					}
				}

				@Override
				public void mouseMoved(MouseEvent e) {
					boolean edge = clip != null && clip.hasSelection() && (Math.abs(e.getX() - xOf(clip.start)) <= 5 || Math.abs(e.getX() - xOf(clip.end)) <= 5);
					setCursor(Cursor.getPredefinedCursor(edge ? Cursor.E_RESIZE_CURSOR : Cursor.TEXT_CURSOR));
				}

				@Override
				public void mouseWheelMoved(MouseWheelEvent e) {
					if (clip != null && e.isShiftDown()) {
						scrollView((int)(e.getPreciseWheelRotation()*60));
					} else if (clip != null) {
						zoom(Math.pow(1.25, e.getPreciseWheelRotation()), e.getX());
					}
				}
			};
			addMouseListener(mouse);
			addMouseMotionListener(mouse);
			addMouseWheelListener(mouse);
			addComponentListener(new ComponentAdapter() {
				@Override
				public void componentResized(ComponentEvent e) {
					fixView();
				}
			});
		}

		int xOf(long sample) {
			return (int)Math.round((sample - clip.viewStart)/clip.perPixel);
		}

		int sampleAt(int x) {
			return (int)Math.max(0, Math.min(clip.audio.length, Math.round(clip.viewStart + x*clip.perPixel)));
		}

		void zoom(double factor, int x) {
			double at = clip.viewStart + x*clip.perPixel;
			clip.perPixel *= factor;
			fixScale();
			clip.viewStart = at - x*clip.perPixel;
			fixView();
		}

		private void fixScale() {
			double all = Math.max(1e-3, clip.audio.length/(double)Math.max(1, getWidth()));
			clip.perPixel = clip.perPixel <= 0 ? all : Math.min(all, Math.max(Math.min(all, 0.05), clip.perPixel));
		}

		void scrollView(int pixels) {
			clip.viewStart += pixels*clip.perPixel;
			fixView();
		}

		void fixView() {
			if (clip != null) {
				fixScale();
				double visible = getWidth()*clip.perPixel;
				clip.viewStart = Math.max(0, Math.min(clip.audio.length - visible, clip.viewStart));
				syncScroll(visible);
			}
			repaint();
		}

		void show(int from, int to) {
			clip.perPixel = Math.max(1, to - from)*1.1/Math.max(1, getWidth());
			fixScale();
			clip.viewStart = (from + (double)to)/2 - getWidth()*clip.perPixel/2;
			fixView();
		}

		void follow(int sample) {
			int x = xOf(sample);
			if (x < 0 || x > getWidth()) {
				clip.viewStart = sample - getWidth()*clip.perPixel*0.05;
				fixView();
			}
		}

		@Override
		protected void paintComponent(Graphics g0) {
			super.paintComponent(g0);
			Graphics2D g = (Graphics2D)g0;
			g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
			int w = getWidth(), h = getHeight();
			if (clip == null) {
				paintWelcome(g, w, h);
				return;
			}
			Audio a = clip.audio;
			int channels = a.ch.length, lane = (h - RULER)/channels;
			for (int c = 0; c < channels; c++) {
				g.setColor(LANE);
				g.fillRect(0, RULER + c*lane + 1, w, lane - 2);
			}
			paintRuler(g, w, h);
			int x0 = xOf(clip.start), x1 = xOf(clip.end);
			if (clip.hasSelection()) {
				g.setColor(new Color(255, 180, 84, 34));
				g.fillRect(x0, RULER, Math.max(1, x1 - x0), h - RULER);
			}
			for (int c = 0; c < channels; c++) {
				paintWave(g, a, c, RULER + c*lane + lane/2, lane/2 - 4, w, x0, x1);
			}
			if (clip.hasSelection()) {
				paintHandles(g, x0, x1, h);
			} else {
				g.setColor(EDGE);
				g.drawLine(x0, RULER, x0, h);
				g.fillPolygon(new int[] {x0 - 5, x0 + 6, x0}, new int[] {RULER - 6, RULER - 6, RULER + 1}, 3);
			}
			if (headClip == clip && head >= 0) {
				g.setColor(HEAD);
				g.fillRect(xOf(head) - 1, 0, 2, h);
				g.fillPolygon(new int[] {xOf(head) - 6, xOf(head) + 6, xOf(head)}, new int[] {0, 0, 9}, 3);
			}
		}

		private void paintWelcome(Graphics2D g, int w, int h) {
			g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
			int bars = 31, top = h/2 - 60;
			for (int i = 0; i < bars; i++) {
				double shape = Math.exp(-Math.pow((i - bars/2)/8.0, 2));
				int size = (int)(6 + 84*shape*(0.45 + 0.55*Math.abs(Math.sin(i*1.7))));
				g.setColor(i%5 == 2 ? EDGE : ACCENT);
				g.fillRoundRect(w/2 + (i - bars/2)*9 - 2, top - size/2, 5, size, 5, 5);
			}
			g.setColor(TEXT);
			g.setFont(getFont().deriveFont(Font.BOLD, 18f));
			center(g, "Trascina qui i tuoi file audio", w, h/2 + 28);
			g.setColor(MUTED);
			g.setFont(getFont().deriveFont(13f));
			center(g, "oppure premi Apri. Se è la prima volta, premi F1 per la guida.", w, h/2 + 54);
			center(g, "MP3  WAV  FLAC  M4A  OGG  OPUS  WMA  AAC  AIFF  AU  AC3  MP2  e l'audio dei video", w, h/2 + 78);
		}

		private void paintHandles(Graphics2D g, int x0, int x1, int h) {
			g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
			g.setColor(EDGE);
			g.fillRect(x0, RULER, 1, h - RULER);
			g.fillRect(x1, RULER, 1, h - RULER);
			int mid = RULER + (h - RULER)/2;
			for (int x : new int[] {x0, x1}) {
				g.setColor(EDGE);
				g.fillRoundRect(x - 4, mid - 16, 9, 32, 8, 8);
				g.setColor(BACK);
				g.drawLine(x - 1, mid - 6, x - 1, mid + 6);
				g.drawLine(x + 1, mid - 6, x + 1, mid + 6);
			}
			String text = time((clip.end - clip.start)/(double)clip.audio.rate);
			g.setFont(getFont().deriveFont(Font.BOLD, 11f));
			int tw = g.getFontMetrics().stringWidth(text) + 14;
			if (x1 - x0 > tw + 10) {
				g.setColor(EDGE);
				g.fillRoundRect((x0 + x1 - tw)/2, RULER + 6, tw, 18, 18, 18);
				g.setColor(BACK);
				g.drawString(text, (x0 + x1 - tw)/2 + 7, RULER + 19);
			}
			g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_OFF);
		}

		private void paintWave(Graphics2D g, Audio a, int c, int mid, int amp, int w, int x0, int x1) {
			g.setColor(GRID);
			g.drawLine(0, mid, w, mid);
			if (clip.perPixel < 1) {
				g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
				Path2D path = new Path2D.Double();
				int first = Math.max(0, (int)clip.viewStart), last = Math.min(a.length - 1, (int)(clip.viewStart + w*clip.perPixel) + 1);
				for (int i = first; i <= last; i++) {
					double x = (i - clip.viewStart)/clip.perPixel, y = mid - amp*Math.max(-1, Math.min(1, a.ch[c][i]));
					if (i == first) {
						path.moveTo(x, y);
					} else {
						path.lineTo(x, y);
					}
				}
				g.setColor(twoTone ? WAVE_CORE : ACCENT);
				g.draw(path);
				g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_OFF);
				return;
			}
			float[] r = new float[3];
			for (int x = 0; x < w; x++) {
				int s = (int)(clip.viewStart + x*clip.perPixel), e = (int)(clip.viewStart + (x + 1)*clip.perPixel);
				if (s >= a.length) {
					break;
				}
				a.range(c, s, Math.min(a.length, e + 1), r);
				boolean in = x >= x0 && x < x1;
				g.setColor(twoTone ? in ? SELECTED : WAVE : in ? EDGE : ACCENT);
				g.drawLine(x, mid - Math.round(amp*Math.min(1, r[1])), x, mid - Math.round(amp*Math.max(-1, r[0])));
				if (!twoTone) {
					continue;
				}
				int core = Math.round(amp*Math.min(r[2], Math.min(1, Math.max(r[1], -r[0]))));
				g.setColor(in ? SELECTED_CORE : WAVE_CORE);
				g.drawLine(x, mid - core, x, mid + core);
			}
		}

		private void paintRuler(Graphics2D g, int w, int h) {
			double[] steps = {0.001, 0.002, 0.005, 0.01, 0.02, 0.05, 0.1, 0.2, 0.5, 1, 2, 5, 10, 15, 30, 60, 120, 300, 600, 900, 1800, 3600, 7200};
			double perSecond = clip.audio.rate/clip.perPixel, step = steps[steps.length - 1];
			for (double s : steps) {
				if (s*perSecond >= 90) {
					step = s;
					break;
				}
			}
			g.setFont(getFont().deriveFont(11f));
			for (long k = (long)Math.floor(clip.viewStart/clip.audio.rate/step); ; k++) {
				int x = xOf(Math.round(k*step*clip.audio.rate));
				if (x > w) {
					break;
				}
				g.setColor(GRID);
				g.drawLine(x, 16, x, h);
				g.setColor(MUTED);
				g.drawString(step >= 1 ? time(k*step).replaceAll("\\.\\d+$", "") : time(k*step), x + 4, 15);
			}
		}

		private void center(Graphics2D g, String s, int w, int y) {
			g.drawString(s, (w - g.getFontMetrics().stringWidth(s))/2, y);
		}
	}

	// ==================== Tempi ====================

	static String time(double seconds) {
		long ms = Math.round(Math.max(0, seconds)*1000);
		long h = ms/3600000, m = ms/60000%60, s = ms/1000%60;
		return h > 0 ? String.format("%d:%02d:%02d.%03d", h, m, s, ms%1000) : String.format("%d:%02d.%03d", m, s, ms%1000);
	}

	/** Accetta "83.5", "1:23,5" e "1:02:03"; restituisce -1 se il testo non è un tempo. */
	static double parseTime(String text) {
		String t = text.trim().replace(',', '.');
		if (!t.matches("(\\d+:){0,2}\\d+(\\.\\d*)?")) {
			return -1;
		}
		double sum = 0;
		for (String part : t.split(":")) {
			sum = sum*60 + Double.parseDouble(part);
		}
		return sum;
	}

	// ==================== Icone disegnate ====================

	/** Icone vettoriali: nitide a ogni ingrandimento dello schermo e senza file da allegare. */
	static final class Glyph implements Icon {
		private static final Map<String, String> SHAPES = new HashMap<>();
		private final String shape;

		static {
			// linee e archi in un quadrato 16×16: M sposta, L linea, O cerchio (centro e raggio), F triangolo o rettangolo pieno
			String[][] all = {
				{"Apri…", "M1 13 L1 3 L6 3 L8 5 L14 5 L14 7 M1 13 L4 7 L16 7 L13 13 L1 13"}, {"Aggiungi file…", "M8 3 L8 13 M3 8 L13 8"},
				{"Registra…", "O8 8 6 F8 8 3"}, {"Unisci audio…", "M1 3 L5 3 L9 8 L15 8 M1 13 L5 13 L9 8 M12 5 L15 8 L12 11"},
				{"Converti più file…", "M2 5 L13 5 M10 2 L13 5 L10 8 M14 11 L3 11 M6 8 L3 11 L6 14"}, {"Salva con nome…", "M8 1 L8 10 M4 6 L8 10 L12 6 M2 11 L2 14 L14 14 L14 11"},
				{"Annulla", "M6 2 L2 6 L6 10 M2 6 L10 6 L13 8 L13 11 L10 13 L6 13"}, {"Ripristina", "M10 2 L14 6 L10 10 M14 6 L6 6 L3 8 L3 11 L6 13 L10 13"},
				{"Guida", "O8 8 7 M6 6 L7 4 L9 4 L10 6 L8 8 L8 9 M8 12 L8 12"}, {"Ascolta", "P4 2 14 8 4 14"}, {"Riprendi", "P4 2 14 8 4 14"}, {"Anteprima", "P4 2 14 8 4 14"},
				{"Pausa", "P3 2 6 2 6 14 3 14 P10 2 13 2 13 14 10 14"}, {"Ferma", "P3 3 13 3 13 13 3 13"},
				{"Ingrandisci", "O7 7 5 M11 11 L15 15 M7 5 L7 9 M5 7 L9 7"}, {"Riduci", "O7 7 5 M11 11 L15 15 M5 7 L9 7"},
				{"Mostra il tratto", "M4 2 L1 2 L1 14 L4 14 M12 2 L15 2 L15 14 L12 14 M6 8 L10 8"}, {"Mostra tutto", "M1 8 L15 8 M4 5 L1 8 L4 11 M12 5 L15 8 L12 11"},
				{"Mantieni solo il tratto", "M4 1 L4 12 L15 12 M1 4 L12 4 L12 15"}, {"Elimina il tratto", "M2 4 L14 4 M6 4 L6 2 L10 2 L10 4 M4 4 L5 14 L11 14 L12 4"},
				{"Estrai", "M7 3 L2 3 L2 14 L13 14 L13 9 M9 2 L14 2 L14 7 M14 2 L7 9"}, {"Taglia", "O4 12 2 O12 12 2 M5 10 L12 1 M11 10 L4 1"},
				{"Velocità", "M1 12 L2 7 L5 4 L8 3 L11 4 L14 7 L15 12 M8 12 L11 7"}, {"Applica la velocità", "M2 8 L6 12 L14 4"},
				{"Sposta su", "M8 13 L8 3 M4 7 L8 3 L12 7"}, {"Sposta giù", "M8 3 L8 13 M4 9 L8 13 L12 9"}, {"Togli", "M3 8 L13 8"}, {"Duplica", "M5 5 L14 5 L14 14 L5 14 L5 5 M2 11 L2 2 L11 2"}
			};
			for (String[] a : all) {
				SHAPES.put(a[0], a[1]);
			}
		}

		private Glyph(String shape) {
			this.shape = shape;
		}

		static Icon of(String name) {
			return SHAPES.containsKey(name) ? new Glyph(SHAPES.get(name)) : null;
		}

		@Override
		public int getIconWidth() {
			return 17;
		}

		@Override
		public int getIconHeight() {
			return 17;
		}

		@Override
		public void paintIcon(Component c, Graphics g0, int x, int y) {
			Graphics2D g = (Graphics2D)g0.create();
			g.translate(x + 0.5, y + 0.5);
			g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
			g.setRenderingHint(RenderingHints.KEY_STROKE_CONTROL, RenderingHints.VALUE_STROKE_PURE);
			g.setStroke(new BasicStroke(1.6f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
			boolean strong = c instanceof JComponent && ((JComponent)c).getClientProperty("accent") != null;
			g.setColor(c != null && !c.isEnabled() ? new Color(0x5E7282) : strong ? BACK : ACCENT);
			Path2D line = new Path2D.Double();
			for (String part : shape.split(" (?=[MLOFP])")) {
				double[] n = Arrays.stream(part.substring(1).split(" ")).mapToDouble(Double::parseDouble).toArray();
				char kind = part.charAt(0);
				if (kind == 'M') {
					line.moveTo(n[0], n[1]);
				} else if (kind == 'L') {
					line.lineTo(n[0], n[1]);
				} else if (kind == 'P') {
					Path2D full = new Path2D.Double();
					full.moveTo(n[0], n[1]);
					for (int i = 2; i < n.length; i += 2) {
						full.lineTo(n[i], n[i + 1]);
					}
					full.closePath();
					g.fill(full);
				} else {
					Shape circle = new java.awt.geom.Ellipse2D.Double(n[0] - n[2], n[1] - n[2], 2*n[2], 2*n[2]);
					if (kind == 'F') {
						g.fill(circle);
					} else {
						g.draw(circle);
					}
				}
			}
			g.draw(line);
			g.dispose();
		}

		static Image app(int size) {
			BufferedImage im = new BufferedImage(size, size, BufferedImage.TYPE_INT_ARGB);
			Graphics2D g = im.createGraphics();
			g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
			g.scale(size/64.0, size/64.0);
			g.setColor(CARD);
			g.fillRoundRect(0, 0, 64, 64, 16, 16);
			int[] heights = {14, 30, 46, 24, 38, 16};
			for (int i = 0; i < heights.length; i++) {
				g.setColor(i == 2 ? EDGE : ACCENT);
				g.fillRoundRect(9 + 8*i, 32 - heights[i]/2, 5, heights[i], 5, 5);
			}
			g.dispose();
			return im;
		}
	}

	// ==================== Guida ====================

	/** Finestra della guida: resta aperta accanto al programma mentre si lavora. */
	static final class Guide extends JDialog {
		private static final long serialVersionUID = 8780386376567044207L;
		static final String[][] PAGES = {
			{"Per cominciare",
				"<p>Con questo programma puoi tagliare, unire, accelerare, rallentare e convertire file audio.</p>"
				+ "<h2>In quattro passi</h2><ol>"
				+ "<li><b>Apri</b> uno o più file, oppure trascinali nella finestra. Compaiono nell'elenco a sinistra.</li>"
				+ "<li><b>Scegli il tratto</b> trascinando il mouse sulla forma d'onda. Se non scegli niente, si lavora su tutto l'audio.</li>"
				+ "<li><b>Modifica</b> con i riquadri in basso o con il menu Effetti.</li>"
				+ "<li><b>Salva con nome</b>, nel formato che preferisci.</li></ol>"
				+ "<h2>Puoi provare senza rischi</h2>"
				+ "<p>Il file originale non cambia, a meno che tu non salvi scegliendo lo stesso nome. Ogni modifica si toglie con <b>Annulla</b> (Ctrl+Z).</p>"
				+ "<p>Nell'elenco, la scritta <i>da salvare</i> indica gli audio con modifiche non ancora salvate.</p>"},
			{"Ascoltare e spostarsi",
				"<h2>Ascolto</h2><ul>"
				+ "<li><b>Ascolta</b> (barra spaziatrice) parte dal punto in cui hai fatto clic. Se c'è un tratto selezionato, suona solo quello.</li>"
				+ "<li>Premendo di nuovo metti in <b>Pausa</b>; <b>Ferma</b> torna all'inizio.</li>"
				+ "<li><b>A ciclo continuo</b> ripete il tratto finché non lo fermi: è comodo per trovare il punto esatto di un taglio.</li></ul>"
				+ "<h2>Ingrandimento</h2><ul>"
				+ "<li>Rotella del mouse: ingrandisce o riduce attorno al puntatore.</li>"
				+ "<li>Maiuscole + rotella: scorre a destra e a sinistra.</li>"
				+ "<li><b>Mostra il tratto</b> e <b>Mostra tutto</b> adattano la vista.</li></ul>"
				+ "<h2>Forma d'onda</h2><p>Dal menu <b>Vista</b> scegli tra quella semplice, di un solo colore, e quella doppia, che mostra i picchi in scuro e il volume medio in chiaro. La scelta resta anche al prossimo avvio.</p>"
				+ "<p>In un audio stereo la riga in alto è il canale sinistro e quella in basso il destro.</p>"},
			{"Tagliare",
				"<h2>Scegliere il tratto</h2><ul>"
				+ "<li>Trascina sulla forma d'onda, poi sposta i due bordi arancioni per correggere.</li>"
				+ "<li>Oppure scrivi i tempi in <b>Inizio</b> e <b>Fine</b>, per esempio <code>1:23.5</code>, <code>83,5</code> o <code>1:02:03</code>.</li>"
				+ "<li><b>Fino alla fine del file</b> imposta la fine da sola.</li>"
				+ "<li><b>Segna qui</b>, durante l'ascolto, prende il punto che stai sentendo.</li></ul>"
				+ "<h2>Che cosa farne</h2><ul>"
				+ "<li><b>Mantieni solo il tratto</b>: butta via tutto il resto.</li>"
				+ "<li><b>Elimina il tratto</b>: lo toglie e riavvicina le due parti.</li>"
				+ "<li><b>Estrai</b>: ne fa un nuovo audio e lascia com'è quello di partenza.</li></ul>"
				+ "<p>Nel menu Modifica trovi anche Taglia, Copia e Incolla (valgono anche tra audio diversi), <b>Dividi in due</b> e <b>Inserisci silenzio</b>.</p>"},
			{"Cambiare velocità",
				"<p>Usa il cursore, scrivi il valore (2 = doppia velocità, 0,5 = metà) oppure scrivi in <b>Nuova durata</b> quanto deve durare il risultato.</p>"
				+ "<h2>Le due modalità</h2><ul>"
				+ "<li><b>Mantieni le frequenze originali</b>: cambia solo la durata. Una voce accelerata resta la stessa voce.</li>"
				+ "<li><b>Cambia anche le frequenze</b>: come un nastro. Accelerando il suono diventa più acuto, rallentando più grave.</li></ul>"
				+ "<h2>Consigli</h2><ul>"
				+ "<li>Con <b>Anteprima</b> senti i primi secondi del risultato prima di applicarlo.</li>"
				+ "<li>Scegli <b>Voce</b> per il parlato e <b>Musica</b> per i brani.</li>"
				+ "<li>Oltre il doppio o sotto la metà della velocità, mantenendo le frequenze, si può sentire qualche imperfezione.</li>"
				+ "<li>Per cambiare la nota senza cambiare la durata usa <b>Effetti &gt; Tonalità</b>.</li></ul>"},
			{"Unire più audio",
				"<p>Apri gli audio e premi <b>Unisci audio</b>. Nella finestra puoi cambiare l'ordine, togliere quelli che non servono, duplicarne uno o aggiungere altri file.</p>"
				+ "<h2>Uno dopo l'altro</h2>"
				+ "<p>Attaccati, separati da una pausa, oppure con una <b>dissolvenza incrociata</b>, in cui uno sfuma mentre comincia il successivo.</p>"
				+ "<h2>Sovrapposti</h2>"
				+ "<p>Suonano insieme, come una voce sopra una musica. In <b>Parte dopo</b> scrivi quando inizia ciascuno, per esempio <code>0:05</code>.</p>"
				+ "<h2>Volume</h2>"
				+ "<p>Fai doppio clic sulla colonna <b>Volume (dB)</b> per cambiarlo: <code>-6</code> dimezza il livello, <code>6</code> lo raddoppia. Una musica di sottofondo sta bene tra <code>-12</code> e <code>-18</code>.</p>"
				+ "<p>Il risultato è un nuovo audio nell'elenco: ricordati di salvarlo.</p>"},
			{"Salvare e convertire",
				"<p><b>Salva con nome</b> salva l'audio in uso. Per salvare solo una parte usa <b>File &gt; Salva solo il tratto selezionato</b>. <b>Converti più file</b> cambia formato a molti file insieme e non sostituisce mai quelli già presenti.</p>"
				+ "<h2>Quale formato scegliere</h2>"
				+ "<table cellpadding='5' cellspacing='0' width='100%'>"
				+ "<tr><td><b>MP3</b></td><td>Si apre ovunque. La scelta giusta se non hai esigenze particolari.</td></tr>"
				+ "<tr><td><b>M4A, AAC</b></td><td>Adatti a telefoni e dispositivi Apple.</td></tr>"
				+ "<tr><td><b>OGG, OPUS</b></td><td>Buona qualità in poco spazio. OPUS è ottimo per la voce.</td></tr>"
				+ "<tr><td><b>FLAC, Apple Lossless</b></td><td>Compressi senza perdere qualità.</td></tr>"
				+ "<tr><td><b>WAV, AIFF, AU</b></td><td>Non compressi: file grandi, ideali per lavorarci ancora.</td></tr>"
				+ "<tr><td><b>WMA, AC3, MP2</b></td><td>Per programmi o apparecchi che li richiedono.</td></tr></table>"
				+ "<h2>Qualità</h2>"
				+ "<p>Per la musica 192 kbit/s o più, per la voce bastano 96 o 128. Convertire un MP3 in WAV o FLAC non gli restituisce la qualità già persa.</p>"},
			{"Effetti",
				"<p>Agiscono sul tratto selezionato oppure, se non c'è, su tutto l'audio.</p><ul>"
				+ "<li><b>Volume</b>: alza o abbassa di quanti decibel vuoi.</li>"
				+ "<li><b>Normalizza</b>: porta il volume al massimo possibile senza distorsione.</li>"
				+ "<li><b>Dissolvenza</b> in entrata e in uscita: il suono compare o svanisce poco a poco.</li>"
				+ "<li><b>Tonalità</b>: più acuto o più grave, con la stessa durata. 12 semitoni sono un'ottava.</li>"
				+ "<li><b>Al contrario</b>: dalla fine all'inizio.</li>"
				+ "<li><b>Azzera</b>: sostituisce il tratto con silenzio, senza accorciare l'audio.</li>"
				+ "<li><b>Togli il silenzio</b>: accorcia l'inizio e la fine quando sono vuoti.</li>"
				+ "<li><b>Converti in mono o in stereo</b>: vale sempre per tutto l'audio.</li></ul>"},
			{"Registrare",
				"<p>Premi <b>Registra</b>: la registrazione comincia subito e la barra mostra il volume del microfono. <b>Termina e usa</b> la mette nell'elenco, <b>Annulla</b> la scarta.</p>"
				+ "<ul><li>Se la barra non si muove, controlla quale microfono è predefinito nelle impostazioni del sistema.</li>"
				+ "<li>Se arriva quasi sempre in fondo, allontanati un po' o abbassa il livello d'ingresso.</li>"
				+ "<li>Dopo la registrazione, <b>Togli il silenzio</b> e <b>Normalizza</b> sono spesso le prime due cose utili.</li></ul>"},
			{"Scorciatoie",
				"<table cellpadding='5' cellspacing='0' width='100%'>"
				+ "<tr><td><b>Barra spaziatrice</b></td><td>Ascolta o mette in pausa</td></tr>"
				+ "<tr><td><b>Ctrl+O</b></td><td>Apri</td></tr>"
				+ "<tr><td><b>Ctrl+S</b></td><td>Salva con nome</td></tr>"
				+ "<tr><td><b>Ctrl+Maiusc+S</b></td><td>Salva solo il tratto selezionato</td></tr>"
				+ "<tr><td><b>Ctrl+Z, Ctrl+Y</b></td><td>Annulla, ripristina</td></tr>"
				+ "<tr><td><b>Ctrl+X, Ctrl+C, Ctrl+V</b></td><td>Taglia, copia, incolla</td></tr>"
				+ "<tr><td><b>Ctrl+A</b></td><td>Seleziona tutto (anche con doppio clic)</td></tr>"
				+ "<tr><td><b>Ctrl+T</b></td><td>Mantieni solo il tratto</td></tr>"
				+ "<tr><td><b>Canc</b></td><td>Elimina il tratto</td></tr>"
				+ "<tr><td><b>Ctrl+E</b></td><td>Estrai il tratto in un nuovo audio</td></tr>"
				+ "<tr><td><b>Ctrl+D</b></td><td>Duplica l'audio</td></tr>"
				+ "<tr><td><b>F2, Ctrl+W</b></td><td>Rinomina, chiudi l'audio</td></tr>"
				+ "<tr><td><b>Maiusc + clic</b></td><td>Allunga la selezione fino al punto scelto</td></tr>"
				+ "<tr><td><b>F1</b></td><td>Questa guida</td></tr></table>"},
			{"Se qualcosa non funziona",
				"<h2>Un formato non si apre o non si salva</h2>"
				+ "<p>Senza FFmpeg il programma usa solo WAV, AIFF e AU. È gratuito e si installa una volta sola, da un terminale:</p>"
				+ "<p>Windows: <code>winget install ffmpeg</code><br>macOS: <code>brew install ffmpeg</code><br>Linux: <code>sudo apt install ffmpeg</code></p>"
				+ "<p>Poi riavvia il programma da un nuovo terminale. Se non lo trova, indica tu il file con <b>File &gt; Imposta FFmpeg</b>.</p>"
				+ "<h2>Memoria insufficiente</h2>"
				+ "<p>L'audio aperto occupa memoria: circa 1,3 GB per un'ora in stereo. Chiudi gli audio che non usi, oppure avvia così:</p>"
				+ "<p><code>java -Xmx6g -Dfile.encoding=UTF-8 AudioEditor.java</code></p>"
				+ "<h2>Lettere accentate sbagliate</h2>"
				+ "<p>Capita con Java 17 o precedenti: aggiungi <code>-Dfile.encoding=UTF-8</code> come nel comando qui sopra.</p>"
				+ "<h2>Il suono è distorto</h2>"
				+ "<p>Il volume supera il massimo: usa <b>Effetti &gt; Normalizza</b>. Quando salvi, il programma ti avvisa da solo.</p>"
				+ "<h2>Un lavoro dura troppo</h2>"
				+ "<p>Premi <b>Interrompi</b>: l'audio resta com'era prima.</p>"}
		};
		private final JList<String> index = new JList<>(Arrays.stream(PAGES).map(p -> p[0]).toArray(String[]::new));
		private final JEditorPane text = new JEditorPane();

		Guide(JFrame owner) {
			super(owner, "Guida", false);
			setModalExclusionType(ModalExclusionType.APPLICATION_EXCLUDE);
			javax.swing.text.html.HTMLEditorKit kit = new javax.swing.text.html.HTMLEditorKit();
			javax.swing.text.html.StyleSheet css = new javax.swing.text.html.StyleSheet();
			css.addStyleSheet(kit.getStyleSheet());
			css.addRule("body {font-family: '" + new JLabel().getFont().getFamily() + "'; font-size: 13pt; color: #D5E0E8; margin: 18px 26px 26px 26px;}");
			css.addRule("h1 {font-size: 21pt; color: #FFFFFF; margin: 0 0 10px 0;}");
			css.addRule("h2 {font-size: 14pt; color: #5BD0BC; margin: 18px 0 4px 0;}");
			css.addRule("p {margin: 6px 0 6px 0;}");
			css.addRule("ul, ol {margin: 4px 0 4px 24px;}");
			css.addRule("li {margin: 5px 0 5px 0;}");
			css.addRule("b {color: #FFFFFF;}");
			css.addRule("code {font-family: Monospaced; color: #FFC878;}");
			css.addRule("td {border-bottom: 1px solid #34495A; vertical-align: top;}");
			kit.setStyleSheet(css);
			text.setEditorKit(kit);
			text.setEditable(false);
			text.setBackground(CARD);
			text.putClientProperty("Nimbus.Overrides", new UIDefaults(new Object[] {"EditorPane[Enabled].backgroundPainter", painter((g, _, w, h) -> {
				g.setColor(CARD);
				g.fillRect(0, 0, w, h);
			})}));
			index.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
			index.setBackground(BACK);
			index.setCellRenderer((_, s, _, on, _) -> {
				JLabel cell = new JLabel(s);
				cell.setOpaque(true);
				cell.setBackground(on ? RAISED : BACK);
				cell.setForeground(on ? Color.WHITE : MUTED);
				cell.setBorder(BorderFactory.createCompoundBorder(BorderFactory.createMatteBorder(0, 3, 0, 0, on ? ACCENT : BACK), BorderFactory.createEmptyBorder(9, 12, 9, 12)));
				return cell;
			});
			index.addListSelectionListener(_ -> {
				String[] p = PAGES[Math.max(0, index.getSelectedIndex())];
				text.setText("<html><body><h1>" + p[0] + "</h1>" + p[1] + "</body></html>");
				text.setCaretPosition(0);
			});
			JScrollPane left = new JScrollPane(index), right = new JScrollPane(text);
			left.setPreferredSize(new Dimension(205, 100));
			right.setHorizontalScrollBarPolicy(JScrollPane.HORIZONTAL_SCROLLBAR_NEVER);
			right.getVerticalScrollBar().setUnitIncrement(18);
			add(left, BorderLayout.WEST);
			add(right);
			getRootPane().registerKeyboardAction(_ -> setVisible(false), KeyStroke.getKeyStroke("ESCAPE"), JComponent.WHEN_ANCESTOR_OF_FOCUSED_COMPONENT);
			setSize(820, 620);
			setMinimumSize(new Dimension(560, 380));
			setLocationRelativeTo(owner);
		}

		void open(int page) {
			index.setSelectedIndex(page);
			index.ensureIndexIsVisible(page);
			setVisible(true);
			toFront();
		}
	}

	// ==================== Finestra principale ====================

	private final DefaultListModel<Clip> clips = new DefaultListModel<>();
	private final JList<Clip> list = new JList<>(clips);
	private final Player player = new Player();
	private Clip clip, headClip;
	private int head = -1;
	private boolean paused, syncing, twoTone = AudioIo.PREFS.getBoolean("twoTone", false);
	private Guide guide;
	private Audio clipboard;
	private final WavePanel wave = new WavePanel();
	private final JScrollBar scroll = new JScrollBar(JScrollBar.HORIZONTAL);
	private final JTextField startField = new JTextField(9), endField = new JTextField(9), durationField = new JTextField(9);
	private final JCheckBox toEnd = new JCheckBox("Fino alla fine del file");
	private final JLabel selectionLabel = new JLabel(" "), clockLabel = new JLabel("0:00.000"), infoLabel = new JLabel(" "), oldDuration = new JLabel(" ");
	private final JButton playButton = new JButton("Ascolta");
	private final JCheckBox loopBox = new JCheckBox("A ciclo continuo");
	private final JSlider speedSlider = new JSlider(-200, 200, 0);
	private final JSpinner speedSpinner = new JSpinner(new SpinnerNumberModel(1.0, 0.1, 10.0, 0.05));
	private final JRadioButton keepPitch = new JRadioButton("Mantieni le frequenze originali", true), movePitch = new JRadioButton("Cambia anche le frequenze (più acuto o più grave)");
	private final JComboBox<String> material = new JComboBox<>(new String[] {"Voce", "Musica"});
	private final List<JComponent> needClip = new ArrayList<>(), needSelection = new ArrayList<>();
	private JMenuItem undoItem, redoItem, pasteItem;
	private JButton undoButton, redoButton;
	private Options lastOptions = new Options();
	private File lastFolder = new File(AudioIo.PREFS.get("folder", System.getProperty("user.home")));

	public AudioEditor() {
		super("Editor audio");
		setIconImages(Arrays.asList(Glyph.app(16), Glyph.app(32), Glyph.app(64), Glyph.app(128)));
		setDefaultCloseOperation(DO_NOTHING_ON_CLOSE);
		addWindowListener(new WindowAdapter() {
			@Override
			public void windowClosing(WindowEvent e) {
				quit();
			}
		});
		setJMenuBar(menus());
		JPanel center = new JPanel(new BorderLayout());
		center.add(wave);
		center.add(scroll, BorderLayout.SOUTH);
		JPanel south = new JPanel(new BorderLayout());
		south.add(transport(), BorderLayout.NORTH);
		JPanel cards = new JPanel(new GridLayout(1, 2, 10, 0));
		cards.setBorder(BorderFactory.createEmptyBorder(2, 10, 6, 10));
		cards.add(cutCard());
		cards.add(speedCard());
		south.add(cards);
		infoLabel.setForeground(MUTED);
		infoLabel.setBorder(BorderFactory.createEmptyBorder(3, 10, 5, 10));
		south.add(infoLabel, BorderLayout.SOUTH);
		JPanel right = new JPanel(new BorderLayout());
		right.add(center);
		right.add(south, BorderLayout.SOUTH);
		JSplitPane split = new JSplitPane(JSplitPane.HORIZONTAL_SPLIT, listPanel(), right);
		split.setDividerLocation(230);
		split.setBorder(null);
		split.setDividerSize(6);
		add(toolbar(), BorderLayout.NORTH);
		add(split);
		scroll.addAdjustmentListener(_ -> {
			if (!syncing && clip != null) {
				clip.viewStart = scroll.getValue()*clip.perPixel;
				wave.fixView();
			}
		});
		installDrop();
		installSpace();
		new Timer(30, _ -> tick()).start();
		setSize(1240, 760);
		setMinimumSize(new Dimension(1200, 640));
		setLocationRelativeTo(null);
		refresh();
	}

	// ---------- Costruzione dell'interfaccia ----------

	private JMenuBar menus() {
		JMenuBar bar = new JMenuBar();
		JMenu file = menu(bar, "File");
		item(file, "Apri…", "ctrl O", null, this::open);
		item(file, "Registra dal microfono…", null, null, this::record);
		file.addSeparator();
		item(file, "Salva con nome…", "ctrl S", needClip, () -> export(false));
		item(file, "Salva solo il tratto selezionato…", "ctrl shift S", needSelection, () -> export(true));
		item(file, "Converti più file…", null, null, this::convert);
		file.addSeparator();
		item(file, "Rinomina…", "F2", needClip, this::rename);
		item(file, "Chiudi questo audio", "ctrl W", needClip, this::closeClip);
		item(file, "Imposta FFmpeg…", null, null, () -> askFfmpeg("FFmpeg serve per tutti i formati tranne WAV, AIFF e AU."));
		file.addSeparator();
		item(file, "Esci", null, null, this::quit);
		JMenu edit = menu(bar, "Modifica");
		undoItem = item(edit, "Annulla", "ctrl Z", null, this::undo);
		redoItem = item(edit, "Ripristina", "ctrl Y", null, this::redo);
		edit.addSeparator();
		item(edit, "Taglia", "ctrl X", needSelection, () -> {
			copy();
			deleteRange();
		});
		item(edit, "Copia", "ctrl C", needSelection, this::copy);
		pasteItem = item(edit, "Incolla nel punto scelto", "ctrl V", null, this::paste);
		item(edit, "Elimina il tratto", "DELETE", needSelection, this::deleteRange);
		item(edit, "Mantieni solo il tratto", "ctrl T", needSelection, this::keepRange);
		item(edit, "Estrai il tratto in un nuovo audio", "ctrl E", needSelection, this::extractRange);
		item(edit, "Dividi in due nel punto scelto", null, needClip, this::splitClip);
		item(edit, "Inserisci silenzio…", null, needClip, this::insertSilence);
		edit.addSeparator();
		item(edit, "Seleziona tutto", "ctrl A", needClip, () -> select(0, clip.audio.length));
		item(edit, "Duplica questo audio", "ctrl D", needClip, () -> addClip(new Clip(clip.name + " (copia)", null, clip.audio, true)));
		JMenu view = menu(bar, "Vista");
		ButtonGroup waves = new ButtonGroup();
		for (boolean two : new boolean[] {false, true}) {
			JRadioButtonMenuItem it = new JRadioButtonMenuItem(two ? "Forma d'onda doppia (picchi e volume medio)" : "Forma d'onda semplice (un solo colore)", two == twoTone);
			it.addActionListener(_ -> {
				twoTone = two;
				AudioIo.PREFS.putBoolean("twoTone", two);
				wave.repaint();
			});
			waves.add(it);
			view.add(it);
		}
		JMenu fx = menu(bar, "Effetti");
		item(fx, "Volume…", null, needClip, () -> number("Volume", "Variazione in decibel (negativa = più basso):", 3, -60, 40, 0.5, v -> effect("Volume", a -> Dsp.gain(a, Dsp.toFactor(v)))));
		item(fx, "Normalizza (volume massimo senza distorsione)", null, needClip, () -> effect("Normalizza", a -> Dsp.normalize(a, -0.3)));
		item(fx, "Dissolvenza in entrata…", null, needClip, () -> number("Dissolvenza in entrata", "Durata in secondi:", 2, 0.01, 600, 0.5, v -> effect("Dissolvenza", a -> Dsp.fade(a, (int)(v*a.rate), 0))));
		item(fx, "Dissolvenza in uscita…", null, needClip, () -> number("Dissolvenza in uscita", "Durata in secondi:", 2, 0.01, 600, 0.5, v -> effect("Dissolvenza", a -> Dsp.fade(a, 0, (int)(v*a.rate)))));
		fx.addSeparator();
		item(fx, "Tonalità (senza cambiare la durata)…", null, needClip, () -> number("Tonalità", "Semitoni (positivi = più acuto, 12 = un'ottava):", 2, -24, 24, 1, v -> effect("Tonalità", a -> Dsp.changePitch(a, v, material.getSelectedIndex() == 1))));
		item(fx, "Al contrario", null, needClip, () -> effect("Al contrario", Dsp::reverse));
		item(fx, "Azzera (silenzio)", null, needSelection, () -> effect("Azzera", a -> Dsp.silence(a.length, a.rate, a.ch.length)));
		item(fx, "Togli il silenzio all'inizio e alla fine…", null, needClip, () -> number("Togli il silenzio", "Considera silenzio ciò che sta sotto (decibel):", -45, -90, -10, 1, v -> effect("Togli il silenzio", a -> Dsp.trimSilence(a, v))));
		fx.addSeparator();
		item(fx, "Converti in mono", null, needClip, () -> whole("Mono", a -> Dsp.conform(a, a.rate, 1)));
		item(fx, "Converti in stereo", null, needClip, () -> whole("Stereo", a -> Dsp.conform(a, a.rate, 2)));
		JMenu help = menu(bar, "Aiuto");
		item(help, "Guida", "F1", null, () -> guide(0));
		item(help, "Scorciatoie da tastiera", null, null, () -> guide(Guide.PAGES.length - 2));
		item(help, "Se qualcosa non funziona", null, null, () -> guide(Guide.PAGES.length - 1));
		return bar;
	}

	private JMenu menu(JMenuBar bar, String name) {
		return bar.add(new JMenu(name));
	}

	private JMenuItem item(JMenu menu, String text, String key, List<JComponent> group, Runnable action) {
		JMenuItem it = new JMenuItem(text);
		it.addActionListener(_ -> action.run());
		if (key != null) {
			it.setAccelerator(KeyStroke.getKeyStroke(key));
		}
		if (group != null) {
			group.add(it);
		}
		menu.add(it);
		return it;
	}

	private JButton button(Container to, String text, String tip, List<JComponent> group, Runnable action) {
		JButton b = new JButton(text);
		b.setToolTipText(tip);
		b.setIcon(Glyph.of(text));
		b.setIconTextGap(7);
		b.addActionListener(_ -> action.run());
		if (group != null) {
			group.add(b);
		}
		to.add(b);
		return b;
	}

	/** Pulsante in evidenza: l'azione principale del suo riquadro. */
	private static JButton accent(JButton b) {
		b.putClientProperty("accent", true);
		b.setForeground(b.isEnabled() ? BACK : new Color(0x5E7282));
		b.addPropertyChangeListener("enabled", _ -> b.setForeground(b.isEnabled() ? BACK : new Color(0x5E7282)));
		return b;
	}

	private JComponent toolbar() {
		JPanel p = new JPanel(new FlowLayout(FlowLayout.LEFT, 6, 8));
		accent(button(p, "Apri…", "Apri uno o più file audio (Ctrl+O)", null, this::open));
		button(p, "Registra…", "Registra dal microfono", null, this::record);
		button(p, "Unisci audio…", "Crea un audio da due o più altri", needClip, this::merge);
		button(p, "Converti più file…", "Cambia formato a molti file insieme", null, this::convert);
		button(p, "Salva con nome…", "Salva nel formato che preferisci (Ctrl+S)", needClip, () -> export(false));
		p.add(Box.createHorizontalStrut(10));
		undoButton = button(p, "Annulla", "Ctrl+Z", null, this::undo);
		redoButton = button(p, "Ripristina", "Ctrl+Y", null, this::redo);
		JPanel end = new JPanel(new FlowLayout(FlowLayout.RIGHT, 10, 8));
		button(end, "Guida", "Come si usa il programma (F1)", null, () -> guide(0));
		JPanel bar = new JPanel(new BorderLayout());
		bar.setBorder(BorderFactory.createCompoundBorder(BorderFactory.createMatteBorder(0, 0, 1, 0, BORDER), BorderFactory.createEmptyBorder(0, 4, 0, 0)));
		bar.add(p);
		bar.add(end, BorderLayout.EAST);
		return bar;
	}

	private JComponent listPanel() {
		list.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
		list.setFixedCellHeight(48);
		list.setBackground(BACK);
		list.setCellRenderer((_, c, _, on, _) -> {
			JLabel name = new JLabel(c.name), info = new JLabel(time(c.audio.seconds()) + (c.audio.ch.length == 1 ? "  mono" : "  stereo") + (c.dirty ? "  da salvare" : ""));
			name.setForeground(TEXT);
			name.setFont(name.getFont().deriveFont(on ? Font.BOLD : Font.PLAIN));
			info.setForeground(c.dirty ? EDGE : MUTED);
			info.setFont(info.getFont().deriveFont(11f));
			JPanel cell = new JPanel(new GridLayout(2, 1));
			cell.add(name);
			cell.add(info);
			cell.setBackground(on ? RAISED : BACK);
			cell.setBorder(BorderFactory.createCompoundBorder(BorderFactory.createMatteBorder(0, 3, 0, 0, on ? ACCENT : BACK), BorderFactory.createEmptyBorder(5, 9, 5, 6)));
			return cell;
		});
		list.addListSelectionListener(_ -> {
			if (list.getSelectedValue() != clip) {
				stop();
				clip = list.getSelectedValue();
				refresh();
			}
		});
		JPanel p = new JPanel(new BorderLayout(0, 4));
		p.setBorder(BorderFactory.createEmptyBorder(8, 10, 10, 4));
		JLabel title = new JLabel("Audio aperti");
		title.setForeground(MUTED);
		p.add(title, BorderLayout.NORTH);
		p.add(new JScrollPane(list));
		p.setMinimumSize(new Dimension(150, 100));
		return p;
	}

	private JComponent transport() {
		JPanel p = new JPanel(new FlowLayout(FlowLayout.LEFT, 6, 6));
		playButton.addActionListener(_ -> togglePlay());
		playButton.setToolTipText("Barra spaziatrice");
		playButton.setIcon(Glyph.of("Ascolta"));
		playButton.setIconTextGap(7);
		accent(playButton);
		playButton.setPreferredSize(new Dimension(112, playButton.getPreferredSize().height));
		needClip.add(playButton);
		p.add(playButton);
		button(p, "Ferma", "Ferma e torna all'inizio", needClip, this::stop);
		loopBox.addActionListener(_ -> player.loop = loopBox.isSelected());
		p.add(loopBox);
		clockLabel.setFont(new Font(Font.MONOSPACED, Font.BOLD, 20));
		clockLabel.setBorder(BorderFactory.createEmptyBorder(0, 4, 0, 4));
		clockLabel.setForeground(ACCENT);
		p.add(clockLabel);
		button(p, "Ingrandisci", "Rotella del mouse", needClip, () -> wave.zoom(0.5, wave.getWidth()/2));
		button(p, "Riduci", "Rotella del mouse", needClip, () -> wave.zoom(2, wave.getWidth()/2));
		button(p, "Mostra il tratto", "Ingrandisce il tratto selezionato", needSelection, () -> wave.show(clip.start, clip.end));
		button(p, "Mostra tutto", null, needClip, () -> wave.show(0, clip.audio.length));
		return p;
	}

	/** Riquadro arrotondato con il titolo in alto. */
	private static Border card(String title) {
		return new AbstractBorder() {
			private static final long serialVersionUID = 7189464390890066232L;

			@Override
			public Insets getBorderInsets(Component c, Insets in) {
				in.set(32, 10, 8, 10);
				return in;
			}

			@Override
			public void paintBorder(Component c, Graphics g0, int x, int y, int w, int h) {
				Graphics2D g = (Graphics2D)g0.create();
				g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
				g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
				g.setColor(BORDER);
				g.drawRoundRect(x, y, w - 1, h - 1, 14, 14);
				Glyph.of(title).paintIcon(null, g, x + 14, y + 11);
				g.setColor(TEXT);
				g.setFont(c.getFont().deriveFont(Font.BOLD, 14f));
				g.drawString(title, x + 38, y + 25);
				g.dispose();
			}
		};
	}

	/** Pannello con sfondo arrotondato, da usare con il bordo card(). */
	private static JPanel cardPanel(String title) {
		JPanel p = new JPanel() {
			private static final long serialVersionUID = -1821243775967298539L;

			@Override
			protected void paintComponent(Graphics g0) {
				Graphics2D g = (Graphics2D)g0.create();
				g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
				g.setColor(CARD);
				g.fillRoundRect(0, 0, getWidth() - 1, getHeight() - 1, 14, 14);
				g.dispose();
			}
		};
		p.setOpaque(false);
		p.setLayout(new BoxLayout(p, BoxLayout.Y_AXIS));
		p.setBorder(card(title));
		return p;
	}

	private static JPanel row(Component... parts) {
		JPanel p = new JPanel(new FlowLayout(FlowLayout.LEFT, 6, 3));
		for (Component c : parts) {
			p.add(c);
		}
		p.setAlignmentX(LEFT_ALIGNMENT);
		p.setOpaque(false);
		return p;
	}

	private JComponent cutCard() {
		JPanel p = cardPanel("Taglia");
		onEdit(startField, this::fieldsChanged);
		onEdit(endField, this::fieldsChanged);
		startField.setToolTipText("Minuti:secondi, per esempio 1:23.5");
		endField.setToolTipText("Minuti:secondi, per esempio 1:23.5");
		toEnd.addActionListener(_ -> {
			endField.setEnabled(!toEnd.isSelected());
			if (toEnd.isSelected()) {
				select(clip.start < clip.audio.length ? clip.start : 0, clip.audio.length);
			}
		});
		needClip.addAll(Arrays.asList(startField, endField, toEnd));
		JPanel first = row(new JLabel("Inizio"), startField), second = row(new JLabel("Fine  "), endField);
		button(first, "Segna qui", "Usa come inizio il punto che stai ascoltando", needClip, () -> mark(true));
		button(second, "Segna qui", "Usa come fine il punto che stai ascoltando", needClip, () -> mark(false));
		second.add(toEnd);
		JPanel actions = row();
		accent(button(actions, "Mantieni solo il tratto", "Butta via tutto il resto (Ctrl+T)", needSelection, this::keepRange));
		button(actions, "Elimina il tratto", "Toglie il tratto e riavvicina il resto (Canc)", needSelection, this::deleteRange);
		button(actions, "Estrai", "Crea un nuovo audio con il tratto (Ctrl+E)", needSelection, this::extractRange);
		p.add(first);
		p.add(second);
		selectionLabel.setForeground(MUTED);
		p.add(row(selectionLabel));
		p.add(actions);
		return p;
	}

	private JComponent speedCard() {
		JPanel p = cardPanel("Velocità");
		ButtonGroup group = new ButtonGroup();
		group.add(keepPitch);
		group.add(movePitch);
		Hashtable<Integer, JLabel> labels = new Hashtable<>();
		String[] names = {"¼×", "½×", "1×", "2×", "4×"};
		for (int i = 0; i < names.length; i++) {
			labels.put(-200 + 100*i, new JLabel(names[i]));
		}
		speedSlider.setLabelTable(labels);
		speedSlider.setPaintLabels(true);
		speedSlider.setPreferredSize(new Dimension(230, 42));
		speedSlider.addChangeListener(_ -> {
			if (!syncing) {
				setSpeed(Math.round(Math.pow(2, speedSlider.getValue()/100.0)*100)/100.0);
			}
		});
		speedSpinner.setEditor(new JSpinner.NumberEditor(speedSpinner, "0.00##"));
		speedSpinner.setPreferredSize(new Dimension(84, speedSpinner.getPreferredSize().height));
		speedSpinner.addChangeListener(_ -> {
			if (!syncing) {
				setSpeed(speed());
			}
		});
		onEdit(durationField, () -> {
			double wanted = parseTime(durationField.getText());
			if (clip != null && wanted > 0) {
				setSpeed(Math.max(0.1, Math.min(10, (clip.to() - clip.from())/(double)clip.audio.rate/wanted)));
			} else {
				syncFields();
			}
		});
		oldDuration.setForeground(MUTED);
		durationField.setToolTipText("Puoi anche scrivere qui la durata che vuoi ottenere");
		material.setToolTipText("Il metodo più adatto a ciò che contiene l'audio");
		movePitch.setToolTipText("Come un nastro: accelerando diventa più acuto, rallentando più grave");
		keepPitch.addActionListener(_ -> material.setEnabled(clip != null));
		movePitch.addActionListener(_ -> material.setEnabled(false));
		needClip.addAll(Arrays.asList(speedSlider, speedSpinner, durationField, keepPitch, movePitch));
		JPanel actions = row();
		button(actions, "Anteprima", "Fa sentire i primi secondi del risultato", needClip, this::previewSpeed);
		accent(button(actions, "Applica la velocità", "Al tratto selezionato oppure a tutto l'audio", needClip, this::applySpeed));
		JPanel top = row(speedSlider, speedSpinner, new JLabel("volte"));
		p.add(top);
		p.add(row(keepPitch, new JLabel("  Adatto a"), material));
		p.add(row(movePitch));
		p.add(row(new JLabel("Nuova durata"), durationField, oldDuration));
		p.add(actions);
		return p;
	}

	private static void onEdit(JTextField f, Runnable action) {
		f.addActionListener(_ -> action.run());
		f.addFocusListener(new FocusAdapter() {
			String before;

			@Override
			public void focusGained(FocusEvent e) {
				before = f.getText();
				f.selectAll();
			}

			@Override
			public void focusLost(FocusEvent e) {
				if (!f.getText().equals(before)) {
					action.run();
				}
			}
		});
	}

	private void installDrop() {
		TransferHandler handler = new TransferHandler() {
			private static final long serialVersionUID = 3722256798791286607L;

			@Override
			public boolean canImport(TransferSupport s) {
				return s.isDataFlavorSupported(DataFlavor.javaFileListFlavor);
			}

			@Override
			@SuppressWarnings("unchecked")
			public boolean importData(TransferSupport s) {
				try {
					List<File> files = (List<File>)s.getTransferable().getTransferData(DataFlavor.javaFileListFlavor);
					SwingUtilities.invokeLater(() -> openFiles(files));
					return true;
				} catch (Exception e) {
					return false;
				}
			}
		};
		getRootPane().setTransferHandler(handler);
		list.setTransferHandler(handler);
	}

	private void installSpace() {
		KeyboardFocusManager.getCurrentKeyboardFocusManager().addKeyEventDispatcher(e -> {
			boolean ours = e.getKeyCode() == KeyEvent.VK_SPACE && isActive() && clip != null && !(e.getComponent() instanceof JTextField);
			if (ours && e.getID() == KeyEvent.KEY_PRESSED) {
				togglePlay();
			}
			return ours;
		});
	}

	// ---------- Stato dell'interfaccia ----------

	/** Aggiorna tutto dopo un cambio di audio o una modifica. */
	private void refresh() {
		boolean has = clip != null;
		needClip.forEach(c -> c.setEnabled(has));
		material.setEnabled(has && keepPitch.isSelected());
		undoItem.setEnabled(has && !clip.undo.isEmpty());
		redoItem.setEnabled(has && !clip.redo.isEmpty());
		undoButton.setEnabled(undoItem.isEnabled());
		redoButton.setEnabled(redoItem.isEnabled());
		pasteItem.setEnabled(has && clipboard != null);
		scroll.setEnabled(has);
		infoLabel.setText(!has ? (AudioIo.ffmpeg == null ? "FFmpeg non trovato: per ora puoi usare solo WAV, AIFF e AU (File > Imposta FFmpeg)." : "Pronto.")
			: clip.name + "   |   durata " + time(clip.audio.seconds()) + "   |   " + clip.audio.rate + " Hz   |   " + (clip.audio.ch.length == 1 ? "mono" : "stereo"));
		if (has) {
			select(clip.start, clip.end);
			wave.fixView();
		} else {
			needSelection.forEach(c -> c.setEnabled(false));
			for (JTextField f : Arrays.asList(startField, endField, durationField)) {
				f.setText("");
			}
			selectionLabel.setText(" ");
			oldDuration.setText(" ");
			toEnd.setSelected(false);
			clockLabel.setText("0:00.000");
			wave.repaint();
		}
		list.repaint();
	}

	private void select(int from, int to) {
		clip.start = clamp(from, 0, clip.audio.length);
		clip.end = clamp(to, clip.start, clip.audio.length);
		if (!player.isPlaying() && paused) {
			stop();
		}
		boolean sel = clip.hasSelection();
		needSelection.forEach(c -> c.setEnabled(sel));
		toEnd.setSelected(sel && clip.end == clip.audio.length);
		endField.setEnabled(!toEnd.isSelected());
		syncFields();
		wave.repaint();
	}

	private void syncFields() {
		double rate = clip.audio.rate;
		startField.setText(time(clip.start/rate));
		endField.setText(time(clip.end/rate));
		selectionLabel.setText(clip.hasSelection() ? "Tratto selezionato: " + time((clip.end - clip.start)/rate) : "Nessun tratto selezionato: trascina sulla forma d'onda o scrivi i tempi");
		durationField.setText(time((clip.to() - clip.from())/rate/speed()));
		oldDuration.setText((clip.hasSelection() ? "solo il tratto (ora " : "tutto l'audio (ora ") + time((clip.to() - clip.from())/rate) + ")");
		if (headClip != clip) {
			clockLabel.setText(time(clip.start/rate));
		}
	}

	private void syncScroll(double visible) {
		syncing = true;
		scroll.setValues((int)(clip.viewStart/clip.perPixel), (int)(visible/clip.perPixel), 0, (int)Math.ceil(clip.audio.length/clip.perPixel));
		scroll.setUnitIncrement(40);
		scroll.setBlockIncrement(Math.max(1, wave.getWidth()*9/10));
		syncing = false;
	}

	private void fieldsChanged() {
		if (clip == null) {
			return;
		}
		double s = parseTime(startField.getText()), e = parseTime(endField.getText());
		if (s < 0 || e < 0) {
			Toolkit.getDefaultToolkit().beep();
			syncFields();
			return;
		}
		// un campo non toccato conserva il punto esatto, senza arrotondarlo al millesimo
		int from = startField.getText().equals(time(clip.start/(double)clip.audio.rate)) ? clip.start : (int)Math.min(clip.audio.length, Math.round(s*clip.audio.rate));
		int to = endField.getText().equals(time(clip.end/(double)clip.audio.rate)) ? clip.end : (int)Math.min(clip.audio.length, Math.round(e*clip.audio.rate));
		select(from, to <= from ? clip.audio.length : to);
	}

	private void mark(boolean start) {
		int at = headClip == clip && head >= 0 ? head : clip.start;
		int from = start ? at : at <= clip.start && !clip.hasSelection() ? 0 : Math.min(clip.start, at);
		select(from, start ? (clip.end > at ? clip.end : clip.audio.length) : at);
	}

	private double speed() {
		return ((Number)speedSpinner.getValue()).doubleValue();
	}

	private void setSpeed(double v) {
		syncing = true;
		speedSpinner.setValue(v);
		speedSlider.setValue((int)Math.round(Math.log(v)/Math.log(2)*100));
		syncing = false;
		if (clip != null) {
			syncFields();
		}
	}

	// ---------- Ascolto ----------

	private void tick() {
		if (player.isPlaying() && headClip == clip && clip != null) {
			head = player.position;
			clockLabel.setText(time(head/(double)clip.audio.rate));
			wave.follow(head);
			wave.repaint();
		}
	}

	private void togglePlay() {
		if (clip == null) {
			return;
		}
		if (player.isPlaying()) {
			boolean preview = headClip != clip;
			player.stop();
			paused = !preview;
			head = preview ? -1 : player.position;
			label(preview ? "Ascolta" : "Riprendi");
			return;
		}
		int end = clip.hasSelection() ? clip.end : clip.audio.length, loopStart = clip.hasSelection() ? clip.start : 0;
		int from = paused && head >= 0 && head < end ? head : clip.start < end ? clip.start : 0;
		startPlayer(clip.audio, from, loopStart, end, clip);
	}

	private void label(String text) {
		playButton.setText(text);
		playButton.setIcon(Glyph.of(text));
	}

	private void startPlayer(Audio a, int from, int loopStart, int end, Clip owner) {
		try {
			player.play(a, from, loopStart, end, this::stop);
			headClip = owner;
			paused = false;
			label("Pausa");
		} catch (Exception e) {
			error("Non riesco a usare l'uscita audio del computer.\n" + e.getMessage());
		}
	}

	private void stop() {
		player.stop();
		paused = false;
		head = -1;
		headClip = null;
		label("Ascolta");
		if (clip != null) {
			clockLabel.setText(time(clip.start/(double)clip.audio.rate));
		}
		wave.repaint();
	}

	private void previewSpeed() {
		stop();
		double speed = speed();
		boolean keep = keepPitch.isSelected(), music = material.getSelectedIndex() == 1;
		int from = clip.hasSelection() ? clip.start : clip.start < clip.audio.length ? clip.start : 0;
		int end = clip.hasSelection() ? clip.end : clip.audio.length;
		int to = (int)Math.min(end, from + Math.round(10*speed*clip.audio.rate));
		Audio a = work("Preparo l'anteprima…", () -> Dsp.changeSpeed(Dsp.slice(clip.audio, from, to), speed, keep, music));
		if (a != null) {
			startPlayer(a, 0, 0, a.length, null);
		}
	}

	// ---------- Modifiche ----------

	/** Mette in uso un nuovo audio per la scheda corrente, ricordando il precedente per "Annulla". */
	private void change(Audio a, int start, int end) {
		if (a == null || a == clip.audio) {
			return;
		}
		if (a.length == 0) {
			error("Così non resterebbe niente dell'audio.");
			return;
		}
		clip.undo.push(new State(clip.audio, clip.start, clip.end));
		clip.redo.clear();
		clip.audio = a;
		clip.start = start;
		clip.end = end;
		clip.dirty = true;
		freeHistory();
		refresh();
	}

	/** La cronologia di tutti gli audio non può superare un terzo della memoria disponibile. */
	private void freeHistory() {
		long limit = Runtime.getRuntime().maxMemory()/3, used = 0;
		for (int i = 0; i < clips.size(); i++) {
			Clip c = clips.get(i);
			for (Iterator<State> it = c.undo.iterator(); it.hasNext(); ) {
				used += it.next().audio.bytes();
				if (used > limit) {
					it.remove();
				}
			}
		}
	}

	/** Applica un effetto al tratto selezionato, oppure a tutto l'audio se non c'è selezione. */
	private boolean effect(String name, UnaryOperator<Audio> f) {
		stop();
		boolean sel = clip.hasSelection();
		int from = clip.from(), to = clip.to(), oldStart = clip.start;
		Audio a = clip.audio;
		int[] size = new int[1];
		Audio b = work(name + "…", () -> {
			Audio piece = f.apply(sel ? Dsp.slice(a, from, to) : a);
			size[0] = piece.length;
			return (sel ? Dsp.replace(a, from, to, piece) : piece).prepare();
		});
		if (b != null) {
			int start = sel ? from : Math.min(b.length, (int)Math.round((double)oldStart/a.length*b.length));
			change(b, start, sel ? from + size[0] : start);
		}
		return b != null;
	}

	private void whole(String name, UnaryOperator<Audio> f) {
		stop();
		Audio a = clip.audio, b = work(name + "…", () -> f.apply(a).prepare());
		if (b != null && b.ch.length != a.ch.length) {
			change(b, clip.start, clip.end);
		}
	}

	private void applySpeed() {
		double speed = speed();
		boolean keep = keepPitch.isSelected(), music = material.getSelectedIndex() == 1;
		if (speed == 1) {
			message("La velocità è già 1×: sposta il cursore o scrivi la durata che vuoi ottenere.");
			return;
		}
		if (effect("Cambio la velocità", a -> Dsp.changeSpeed(a, speed, keep, music))) {
			setSpeed(1);
		}
	}

	private void keepRange() {
		stop();
		Audio a = clip.audio;
		int from = clip.start, to = clip.end;
		change(work("Taglio…", () -> Dsp.slice(a, from, to).prepare()), 0, 0);
	}

	private void deleteRange() {
		stop();
		Audio a = clip.audio;
		int from = clip.start, to = clip.end;
		change(work("Elimino il tratto…", () -> Dsp.replace(a, from, to, Dsp.silence(0, a.rate, a.ch.length)).prepare()), from, from);
	}

	private void extractRange() {
		Audio a = clip.audio;
		int from = clip.start, to = clip.end;
		Audio b = work("Estraggo il tratto…", () -> Dsp.slice(a, from, to).prepare());
		if (b != null) {
			addClip(new Clip(clip.name + " (tratto)", null, b, true));
		}
	}

	private void splitClip() {
		int at = headClip == clip && head >= 0 ? head : clip.start;
		if (at <= 0 || at >= clip.audio.length) {
			message("Fai prima clic sulla forma d'onda, nel punto in cui vuoi dividere l'audio.");
			return;
		}
		String name = clip.name;
		Audio a = clip.audio;
		addClip(new Clip(name + " (parte 1)", null, Dsp.slice(a, 0, at), true));
		addClip(new Clip(name + " (parte 2)", null, Dsp.slice(a, at, a.length), true));
	}

	private void copy() {
		clipboard = Dsp.slice(clip.audio, clip.start, clip.end);
		refresh();
	}

	private void paste() {
		insert(clipboard);
	}

	private void insert(Audio piece) {
		stop();
		Audio a = clip.audio;
		int from = clip.start, to = clip.end;
		Audio b = work("Inserisco…", () -> Dsp.replace(a, from, to, piece).prepare());
		if (b != null) {
			change(b, from, from + b.length - a.length + to - from);
		}
	}

	private void insertSilence() {
		number("Inserisci silenzio", "Durata in secondi:", 1, 0.01, 3600, 0.5, v -> insert(Dsp.silence((int)(v*clip.audio.rate), clip.audio.rate, 1)));
	}

	private void undo() {
		stop();
		clip.restore(clip.undo, clip.redo);
		refresh();
	}

	private void redo() {
		stop();
		clip.restore(clip.redo, clip.undo);
		refresh();
	}

	// ---------- Apertura, chiusura, salvataggio ----------

	private void addClip(Clip c) {
		clips.addElement(c);
		list.setSelectedValue(c, true);
	}

	private void rename() {
		String s = (String)JOptionPane.showInputDialog(this, "Nome:", "Rinomina", JOptionPane.PLAIN_MESSAGE, null, null, clip.name);
		if (s != null && !s.isBlank()) {
			clip.name = s.trim();
			refresh();
		}
	}

	private void closeClip() {
		if (!clip.dirty || confirm("\"" + clip.name + "\" ha modifiche non salvate. Lo chiudo lo stesso?")) {
			stop();
			int i = clips.indexOf(clip);
			clips.remove(i);
			if (!clips.isEmpty()) {
				list.setSelectedIndex(Math.min(i, clips.size() - 1));
			}
		}
	}

	private void quit() {
		long unsaved = Collections.list(clips.elements()).stream().filter(c -> c.dirty).count();
		if (unsaved == 0 || confirm((unsaved == 1 ? "Un audio ha" : unsaved + " audio hanno") + " modifiche non salvate. Esco lo stesso?")) {
			player.stop();
			dispose();
			System.exit(0);
		}
	}

	private File[] chooseFiles(String title) {
		FileDialog d = new FileDialog(this, title, FileDialog.LOAD);
		d.setMultipleMode(true);
		d.setDirectory(lastFolder.getPath());
		d.setVisible(true);
		File[] files = d.getFiles();
		if (files.length > 0) {
			rememberFolder(files[0].getParentFile());
		}
		return files;
	}

	private void rememberFolder(File folder) {
		lastFolder = folder;
		AudioIo.PREFS.put("folder", folder.getPath());
	}

	private void open() {
		openFiles(Arrays.asList(chooseFiles("Apri audio")));
	}

	void openFiles(List<File> files) {
		for (File f : files) {
			Audio a = work("Apro " + f.getName() + "…", () -> AudioIo.load(f).prepare());
			if (a != null) {
				addClip(new Clip(baseName(f), f, a, false));
			} else if (Job.cancelled) {
				break;
			}
		}
	}

	static String baseName(File f) {
		return f.getName().replaceFirst("\\.[^.]+$", "");
	}

	private void export(boolean onlySelection) {
		stop();
		FormatPanel panel = new FormatPanel(lastOptions);
		String what = onlySelection ? "Salvo solo il tratto selezionato (" + time((clip.end - clip.start)/(double)clip.audio.rate) + ")." : "Salvo tutto l'audio (" + time(clip.audio.seconds()) + ").";
		JPanel box = new JPanel(new BorderLayout(0, 10));
		box.add(new JLabel(what), BorderLayout.NORTH);
		box.add(panel);
		if (!ask(box, "Salva con nome", "Scegli dove…")) {
			return;
		}
		Options o = lastOptions = panel.read();
		FileDialog d = new FileDialog(this, "Salva con nome", FileDialog.SAVE);
		d.setDirectory(lastFolder.getPath());
		d.setFile(clip.name.replaceAll("[\\\\/:*?\"<>|]", "_") + "." + o.format.ext);
		d.setVisible(true);
		if (d.getFile() == null) {
			return;
		}
		File typed = new File(d.getDirectory(), d.getFile());
		boolean complete = typed.getName().toLowerCase().endsWith("." + o.format.ext);
		File target = complete ? typed : new File(typed.getPath() + "." + o.format.ext);
		// se ho aggiunto io l'estensione, il sistema non ha potuto chiedere conferma
		if (complete || !target.exists() || confirm("\"" + target.getName() + "\" esiste già. Lo sostituisco?")) {
			rememberFolder(target.getParentFile());
			exportTo(target, o, onlySelection);
		}
	}

	void exportTo(File target, Options o, boolean onlySelection) {
		Clip c = clip;
		Audio a = onlySelection ? Dsp.slice(c.audio, c.start, c.end) : c.audio;
		boolean lower = Dsp.peak(a) > 1.0001 && confirm("Il volume supera il massimo e l'audio salvato risulterebbe distorto.\nLo abbasso quanto basta?");
		Boolean ok = work("Salvo " + target.getName() + "…", () -> {
			AudioIo.save(lower ? Dsp.limit(a) : a, target, o, c.source);
			return true;
		});
		if (ok != null) {
			c.dirty = c.dirty && onlySelection;
			refresh();
			infoLabel.setText("Salvato: " + target.getPath());
		}
	}

	/** Scelta di formato, qualità, frequenza e canali, usata sia per salvare sia per convertire. */
	static final class FormatPanel extends JPanel {
		private static final long serialVersionUID = -4698091058832793364L;
		private static final Integer[] KBPS = {64, 96, 128, 160, 192, 256, 320}, RATES = {0, 8000, 16000, 22050, 32000, 44100, 48000, 96000};
		private final JComboBox<Format> format = new JComboBox<>(Format.ALL);
		private final JComboBox<String> quality = new JComboBox<>(), rate = new JComboBox<>(), channels = new JComboBox<>(new String[] {"Come l'originale", "Mono", "Stereo"});

		FormatPanel(Options o) {
			super(new GridLayout(0, 2, 8, 8));
			for (int r : RATES) {
				rate.addItem(r == 0 ? "Come l'originale" : r + " Hz");
			}
			format.addActionListener(_ -> fillQuality(192, 16));
			format.setMaximumRowCount(Format.ALL.length);
			format.setSelectedItem(o.format);
			fillQuality(o.kbps, o.bits);
			rate.setSelectedIndex(Math.max(0, Arrays.asList(RATES).indexOf(o.rate)));
			channels.setSelectedIndex(o.channels);
			String[] names = {"Formato", "Qualità", "Frequenza di campionamento", "Canali"};
			JComponent[] boxes = {format, quality, rate, channels};
			for (int i = 0; i < names.length; i++) {
				add(new JLabel(names[i]));
				add(boxes[i]);
			}
		}

		private void fillQuality(int kbps, int bits) {
			quality.removeAllItems();
			if (((Format)format.getSelectedItem()).lossless) {
				quality.addItem("16 bit (come un CD)");
				quality.addItem("24 bit (da studio)");
				quality.setSelectedIndex(bits == 24 ? 1 : 0);
			} else {
				for (int k : KBPS) {
					quality.addItem(k + " kbit/s");
				}
				quality.setSelectedIndex(Math.max(0, Arrays.asList(KBPS).indexOf(kbps)));
			}
		}

		Options read() {
			Options o = new Options();
			o.format = (Format)format.getSelectedItem();
			o.kbps = o.format.lossless ? 192 : KBPS[quality.getSelectedIndex()];
			o.bits = o.format.lossless && quality.getSelectedIndex() == 1 ? 24 : 16;
			o.rate = RATES[rate.getSelectedIndex()];
			o.channels = channels.getSelectedIndex();
			return o;
		}
	}

	private void convert() {
		File[] files = chooseFiles("Scegli i file da convertire");
		if (files.length == 0) {
			return;
		}
		FormatPanel panel = new FormatPanel(lastOptions);
		JTextField folder = new JTextField(files[0].getParent(), 26);
		JButton browse = new JButton("Sfoglia…");
		browse.addActionListener(_ -> {
			JFileChooser ch = new JFileChooser(folder.getText());
			ch.setFileSelectionMode(JFileChooser.DIRECTORIES_ONLY);
			if (ch.showDialog(this, "Scegli questa cartella") == JFileChooser.APPROVE_OPTION) {
				folder.setText(ch.getSelectedFile().getPath());
			}
		});
		JPanel box = new JPanel(new BorderLayout(0, 10));
		box.add(new JLabel(files.length == 1 ? "File da convertire: " + files[0].getName() : "File da convertire: " + files.length), BorderLayout.NORTH);
		box.add(panel);
		box.add(row(new JLabel("Cartella"), folder, browse), BorderLayout.SOUTH);
		if (ask(box, "Converti", "Converti")) {
			lastOptions = panel.read();
			convertFiles(files, new File(folder.getText()), lastOptions);
		}
	}

	void convertFiles(File[] files, File folder, Options o) {
		List<String> failed = new ArrayList<>();
		int[] done = {0};
		Boolean ok = work("Converto…", () -> {
			if (!folder.isDirectory() && !folder.mkdirs()) {
				throw new IOException("Non riesco a creare la cartella " + folder);
			}
			for (File f : files) {
				Job.note = "Converto " + (done[0] + failed.size() + 1) + " di " + files.length + ": " + f.getName();
				Job.step(-1);
				try {
					File target = new File(folder, baseName(f) + "." + o.format.ext);
					for (int n = 1; target.exists(); n++) {
						target = new File(folder, baseName(f) + " (" + n + ")." + o.format.ext);
					}
					AudioIo.save(AudioIo.load(f), target, o, f);
					done[0]++;
				} catch (AudioIo.NoFfmpeg e) {
					throw e;
				} catch (IOException e) {
					Job.check();
					failed.add(e.getMessage().split("\n")[0]);
				}
			}
			return true;
		});
		if (ok != null) {
			String text = "File convertiti: " + done[0] + " di " + files.length + "\nCartella: " + folder;
			if (failed.isEmpty()) {
				message(text);
			} else {
				error(text + "\n\nNon riusciti:\n" + String.join("\n", failed));
			}
		}
	}

	// ---------- Unione ----------

	static final class Part {
		final Clip clip;
		double volume, start;

		Part(Clip clip) {
			this.clip = clip;
		}
	}

	private void merge() {
		stop();
		List<Part> parts = new ArrayList<>();
		for (Clip c : Collections.list(clips.elements())) {
			parts.add(new Part(c));
		}
		JRadioButton after = new JRadioButton("Uno dopo l'altro", true), together = new JRadioButton("Sovrapposti (suonano insieme)");
		ButtonGroup group = new ButtonGroup();
		group.add(after);
		group.add(together);
		AbstractTableModel model = new AbstractTableModel() {
			private static final long serialVersionUID = 2494756957449084226L;

			@Override
			public int getRowCount() {
				return parts.size();
			}

			@Override
			public int getColumnCount() {
				return 5;
			}

			@Override
			public String getColumnName(int c) {
				return new String[] {"N.", "Audio", "Durata", "Volume (dB)", "Parte dopo"}[c];
			}

			@Override
			public boolean isCellEditable(int r, int c) {
				return c == 3 || c == 4 && together.isSelected();
			}

			@Override
			public Object getValueAt(int r, int c) {
				Part p = parts.get(r);
				return c == 0 ? r + 1 : c == 1 ? p.clip.name : c == 2 ? time(p.clip.audio.seconds()) : c == 3 ? String.valueOf(p.volume) : together.isSelected() ? time(p.start) : "—";
			}

			@Override
			public void setValueAt(Object v, int r, int c) {
				try {
					if (c == 3) {
						parts.get(r).volume = Math.max(-80, Math.min(40, Double.parseDouble(v.toString().trim().replace(',', '.'))));
					} else {
						parts.get(r).start = Math.max(0, parseTime(v.toString()));
					}
				} catch (NumberFormatException e) {
					Toolkit.getDefaultToolkit().beep();
				}
			}
		};
		JTable table = new JTable(model);
		table.setRowHeight(24);
		table.putClientProperty("terminateEditOnFocusLost", true);
		table.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
		int[] widths = {30, 240, 90, 90, 90};
		for (int i = 0; i < widths.length; i++) {
			table.getColumnModel().getColumn(i).setPreferredWidth(widths[i]);
		}
		JPanel tools = new JPanel(new GridLayout(0, 1, 0, 6));
		IntConsumer move = d -> {
			int r = table.getSelectedRow();
			if (r >= 0 && r + d >= 0 && r + d < parts.size()) {
				Collections.swap(parts, r, r + d);
				model.fireTableDataChanged();
				table.setRowSelectionInterval(r + d, r + d);
			}
		};
		button(tools, "Sposta su", null, null, () -> move.accept(-1));
		button(tools, "Sposta giù", null, null, () -> move.accept(1));
		button(tools, "Togli", "Non lo usa nell'unione, ma resta aperto", null, () -> {
			if (table.getSelectedRow() >= 0) {
				parts.remove(table.getSelectedRow());
				model.fireTableDataChanged();
			}
		});
		button(tools, "Duplica", "Aggiunge ancora lo stesso audio", null, () -> {
			if (table.getSelectedRow() >= 0) {
				parts.add(new Part(parts.get(table.getSelectedRow()).clip));
				model.fireTableDataChanged();
			}
		});
		button(tools, "Aggiungi file…", null, null, () -> {
			int before = clips.size();
			open();
			for (int i = before; i < clips.size(); i++) {
				parts.add(new Part(clips.get(i)));
			}
			model.fireTableDataChanged();
		});
		JComboBox<String> between = new JComboBox<>(new String[] {"Nessuna pausa", "Pausa di", "Dissolvenza incrociata di"});
		JSpinner seconds = new JSpinner(new SpinnerNumberModel(1.0, 0.01, 600.0, 0.5));
		seconds.setPreferredSize(new Dimension(80, seconds.getPreferredSize().height));
		seconds.setEnabled(false);
		between.addActionListener(_ -> seconds.setEnabled(between.getSelectedIndex() > 0));
		JCheckBox safe = new JCheckBox("Abbassa il volume se il risultato sarebbe distorto", true);
		ActionListener mode = _ -> {
			between.setEnabled(after.isSelected());
			seconds.setEnabled(after.isSelected() && between.getSelectedIndex() > 0);
			model.fireTableDataChanged();
		};
		after.addActionListener(mode);
		together.addActionListener(mode);
		JPanel south = new JPanel();
		south.setLayout(new BoxLayout(south, BoxLayout.Y_AXIS));
		south.add(row(after, between, seconds, new JLabel("secondi")));
		south.add(row(together, new JLabel("indica in \"Parte dopo\" quando inizia ciascuno")));
		south.add(row(safe));
		JScrollPane pane = new JScrollPane(table);
		pane.setPreferredSize(new Dimension(560, 220));
		JPanel side = new JPanel(new BorderLayout());
		side.add(tools, BorderLayout.NORTH);
		JPanel box = new JPanel(new BorderLayout(8, 8));
		box.add(pane);
		box.add(side, BorderLayout.EAST);
		box.add(south, BorderLayout.SOUTH);
		if (!ask(box, "Unisci audio", "Crea il nuovo audio")) {
			return;
		}
		if (table.isEditing()) {
			table.getCellEditor().stopCellEditing();
		}
		if (parts.size() < 2) {
			message("Servono almeno due audio: aprine un altro, oppure usa \"Duplica\" per mettere due volte lo stesso.");
			return;
		}
		int kind = between.getSelectedIndex();
		double secs = ((Number)seconds.getValue()).doubleValue();
		mergeParts(parts, together.isSelected(), kind == 0 ? 0 : kind == 1 ? secs : -secs, safe.isSelected());
	}

	void mergeParts(List<Part> parts, boolean together, double gap, boolean safe) {
		Audio a = work("Unisco gli audio…", () -> {
			List<Audio> list = new ArrayList<>();
			for (Part p : parts) {
				list.add(p.volume == 0 ? p.clip.audio : Dsp.gain(p.clip.audio, Dsp.toFactor(p.volume)));
			}
			Audio r = together ? Dsp.mix(list, parts.stream().mapToDouble(p -> p.start).toArray()) : Dsp.join(list, gap);
			return (safe ? Dsp.limit(r) : r).prepare();
		});
		if (a != null) {
			addClip(new Clip("Unione", null, a, true));
		}
	}

	// ---------- Registrazione ----------

	private void record() {
		stop();
		AudioFormat fmt = new AudioFormat(44100, 16, 1, true, false);
		TargetDataLine line;
		try {
			line = AudioSystem.getTargetDataLine(fmt);
			line.open(fmt);
		} catch (Exception e) {
			error("Non trovo un microfono utilizzabile.\nControlla che sia collegato e che il sistema permetta a Java di usarlo.");
			return;
		}
		ByteArrayOutputStream data = new ByteArrayOutputStream();
		boolean[] on = {true};
		int[] level = {0};
		Thread t = new Thread(() -> {
			byte[] buf = new byte[4410];
			while (on[0]) {
				int n = line.read(buf, 0, buf.length), top = 0;
				for (int i = 0; i + 1 < n; i += 2) {
					top = Math.max(top, Math.abs(buf[i]&255|buf[i + 1]<<8));
				}
				level[0] = top;
				synchronized (data) {
					data.write(buf, 0, Math.max(0, n));
				}
			}
		});
		t.setDaemon(true);
		line.start();
		t.start();
		JLabel clock = new JLabel("0:00.000", JLabel.CENTER);
		clock.setFont(new Font(Font.MONOSPACED, Font.BOLD, 26));
		JProgressBar meter = new JProgressBar(0, 32768);
		Timer timer = new Timer(60, _ -> {
			clock.setText(time(data.size()/2/44100.0));
			meter.setValue(level[0]);
		});
		timer.start();
		JPanel box = new JPanel(new BorderLayout(0, 10));
		box.add(new JLabel("Sto registrando…"), BorderLayout.NORTH);
		box.add(clock);
		box.add(meter, BorderLayout.SOUTH);
		boolean keep = ask(box, "Registrazione", "Termina e usa");
		timer.stop();
		on[0] = false;
		line.stop();
		line.close();
		try {
			t.join(1000);
			byte[] bytes;
			synchronized (data) {
				bytes = data.toByteArray();
			}
			if (keep && bytes.length > 2) {
				addClip(new Clip("Registrazione", null, AudioIo.readSamples(new ByteArrayInputStream(bytes), fmt), true));
			}
		} catch (IOException | InterruptedException e) {
			error("La registrazione non è riuscita.\n" + e.getMessage());
		}
	}

	// ---------- Finestre di servizio ----------

	/** Esegue un lavoro senza bloccare la finestra; restituisce null se fallisce o viene interrotto. */
	private <T> T work(String title, Callable<T> job) {
		Job.cancelled = false;
		Job.progress = -1;
		Job.note = title;
		JDialog d = new JDialog(this, "Un momento…", true);
		FutureTask<T> task = new FutureTask<>(() -> {
			try {
				return job.call();
			} finally {
				SwingUtilities.invokeLater(d::dispose);
			}
		});
		Thread t = new Thread(task, "work");
		t.setDaemon(true);
		t.start();
		try {
			try {
				task.get(200, TimeUnit.MILLISECONDS);
			} catch (TimeoutException e) {
				showProgress(d);
			}
			return task.get();
		} catch (ExecutionException e) {
			Throwable c = e.getCause();
			while (!(c instanceof OutOfMemoryError) && !(c instanceof CancellationException) && c.getCause() != null) {
				c = c.getCause();
			}
			if (c instanceof AudioIo.NoFfmpeg) {
				askFfmpeg(c.getMessage());
			} else if (c instanceof OutOfMemoryError) {
				error("Memoria insufficiente per questo audio.\nChiudi quelli che non ti servono, oppure avvia il programma con più memoria:\njava -Xmx6g AudioEditor.java");
			} else if (!Job.cancelled) {
				error(c.getMessage() == null ? c.toString() : c.getMessage());
			}
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
		}
		return null;
	}

	private void showProgress(JDialog d) {
		JLabel label = new JLabel(Job.note);
		JProgressBar bar = new JProgressBar(0, 1000);
		bar.setPreferredSize(new Dimension(380, 20));
		JButton stop = new JButton("Interrompi");
		stop.addActionListener(_ -> {
			stop.setEnabled(false);
			Job.cancel();
		});
		Timer timer = new Timer(80, _ -> {
			double p = Job.progress;
			bar.setIndeterminate(p < 0);
			bar.setValue((int)(p*1000));
			label.setText(Job.note);
		});
		timer.start();
		JPanel box = new JPanel(new BorderLayout(0, 10));
		box.setBorder(BorderFactory.createEmptyBorder(14, 16, 12, 16));
		box.add(label, BorderLayout.NORTH);
		box.add(bar);
		JPanel south = new JPanel(new FlowLayout(FlowLayout.RIGHT, 0, 0));
		south.add(stop);
		box.add(south, BorderLayout.SOUTH);
		d.setDefaultCloseOperation(DO_NOTHING_ON_CLOSE);
		d.setContentPane(box);
		d.pack();
		d.setLocationRelativeTo(this);
		d.setVisible(true);
		timer.stop();
	}

	private boolean ask(Object content, String title, String okText) {
		Object[] options = {okText, "Annulla"};
		return JOptionPane.showOptionDialog(this, content, title, JOptionPane.DEFAULT_OPTION, JOptionPane.PLAIN_MESSAGE, null, options, options[0]) == 0;
	}

	private boolean confirm(String text) {
		Object[] options = {"Sì", "No"};
		return JOptionPane.showOptionDialog(this, text, "Conferma", JOptionPane.DEFAULT_OPTION, JOptionPane.QUESTION_MESSAGE, null, options, options[1]) == 0;
	}

	private void message(String text) {
		JOptionPane.showMessageDialog(this, text, "Editor audio", JOptionPane.INFORMATION_MESSAGE);
	}

	private void error(String text) {
		JOptionPane.showMessageDialog(this, text, "Editor audio", JOptionPane.ERROR_MESSAGE);
	}

	private void number(String title, String label, double value, double min, double max, double step, DoubleConsumer action) {
		JSpinner s = new JSpinner(new SpinnerNumberModel(value, min, max, step));
		s.setPreferredSize(new Dimension(100, s.getPreferredSize().height));
		String where = clip.hasSelection() && !title.startsWith("Inserisci") ? "Agisce solo sul tratto selezionato." : title.startsWith("Inserisci") ? "Va nel punto in cui hai fatto clic." : "Agisce su tutto l'audio.";
		JPanel box = new JPanel(new BorderLayout(0, 8));
		box.add(row(new JLabel(label), s));
		box.add(new JLabel("  " + where), BorderLayout.SOUTH);
		if (ask(box, title, "Applica")) {
			try {
				s.commitEdit();
			} catch (java.text.ParseException e) {
				// testo non valido: resta l'ultimo valore corretto
			}
			action.accept(((Number)s.getValue()).doubleValue());
		}
	}

	private void askFfmpeg(String reason) {
		String now = AudioIo.ffmpeg == null ? "Ora non è stato trovato." : "Ora uso: " + AudioIo.ffmpeg;
		String text = reason + "\n" + now + "\n\nÈ un programma gratuito. Per installarlo, da un terminale:\n"
			+ "   Windows:  winget install ffmpeg\n   macOS:  brew install ffmpeg\n   Linux:  sudo apt install ffmpeg\n\n"
			+ "Poi premi \"Cerca di nuovo\", oppure indica tu il file ffmpeg.";
		Object[] options = {"Cerca di nuovo", "Scegli il file…", "Chiudi"};
		int r = JOptionPane.showOptionDialog(this, text, "FFmpeg", JOptionPane.DEFAULT_OPTION, JOptionPane.INFORMATION_MESSAGE, null, options, options[0]);
		if (r == 0) {
			AudioIo.ffmpeg = AudioIo.findFfmpeg();
			message(AudioIo.ffmpeg == null ? "Non l'ho trovato. Se lo hai appena installato, chiudi e riavvia il programma da un nuovo terminale." : "Trovato: " + AudioIo.ffmpeg);
		} else if (r == 1) {
			FileDialog d = new FileDialog(this, "Dov'è ffmpeg?", FileDialog.LOAD);
			d.setVisible(true);
			String path = d.getFile() == null ? null : new File(d.getDirectory(), d.getFile()).getPath();
			if (path != null && AudioIo.works(path)) {
				AudioIo.ffmpeg = path;
				AudioIo.PREFS.put("ffmpeg", path);
			} else if (path != null) {
				error("Questo file non è FFmpeg.");
			}
		}
		refresh();
	}

	private void guide(int page) {
		if (guide == null) {
			guide = new Guide(this);
		}
		guide.open(page);
	}

	// ---------- Aspetto ----------

	/** Tema scuro: parte da Nimbus e sostituisce i suoi rilievi con forme piatte. */
	private static void look() {
		Object[][] colors = {
			{"control", PANEL}, {"info", CARD}, {"nimbusBase", new Color(0x1B2A35)}, {"nimbusBlueGrey", new Color(0x2A3C4B)}, {"nimbusLightBackground", BACK},
			{"text", TEXT}, {"nimbusDisabledText", new Color(0x5E7282)}, {"nimbusSelectedText", Color.WHITE}, {"nimbusSelectionBackground", new Color(0x2B6F72)},
			{"nimbusFocus", ACCENT}, {"nimbusOrange", ACCENT}, {"menuText", TEXT}, {"controlText", TEXT}, {"infoText", TEXT}
		};
		for (Object[] c : colors) {
			UIManager.put(c[0], c[1]);
		}
		try {
			UIManager.setLookAndFeel("javax.swing.plaf.nimbus.NimbusLookAndFeel");
			UIDefaults d = UIManager.getLookAndFeelDefaults();
			boolean segoe = Arrays.asList(GraphicsEnvironment.getLocalGraphicsEnvironment().getAvailableFontFamilyNames()).contains("Segoe UI");
			d.put("defaultFont", new Font(segoe ? "Segoe UI" : Font.SANS_SERIF, Font.PLAIN, 13));
			for (Object key : new ArrayList<>(d.keySet())) {
				String k = key.toString();
				if (k.endsWith("Painter")) {
					Painter<JComponent> flat = flat(k);
					if (flat != null) {
						d.put(key, flat);
					}
				} else if (k.contains("Menu") && k.endsWith("].textForeground") && !k.contains("Disabled")) {
					// Nimbus lascia scure le scritte dei menu: qui serve il chiaro
					d.put(key, TEXT);
				}
			}
			for (String k : new String[] {"Button[Default].textForeground", "Button[Default+Focused].textForeground", "Button[Default+MouseOver].textForeground", "Button[Default+Focused+MouseOver].textForeground", "Button[Default+Pressed].textForeground", "Button[Default+Focused+Pressed].textForeground"}) {
				d.put(k, BACK);
			}
			d.put("Button.contentMargins", new Insets(7, 13, 7, 13));
			d.put("TextField.contentMargins", new Insets(6, 8, 6, 8));
			d.put("ScrollBar:\"ScrollBar.button\".size", 0);
			d.put("Table.alternateRowColor", LANE);
			d.put("Table.gridColor", GRID);
			d.put("PopupMenu.contentMargins", new Insets(5, 1, 5, 1));
		} catch (Exception e) {
			// Nimbus non disponibile: resta l'aspetto predefinito
		}
		String[][] texts = {
			{"OptionPane.okButtonText", "OK"}, {"OptionPane.cancelButtonText", "Annulla"}, {"FileChooser.cancelButtonText", "Annulla"},
			{"FileChooser.lookInLabelText", "Cerca in:"}, {"FileChooser.folderNameLabelText", "Cartella:"}, {"FileChooser.filesOfTypeLabelText", "Tipo:"},
			{"FileChooser.acceptAllFileFilterText", "Tutti i file"}
		};
		for (String[] t : texts) {
			UIManager.put(t[0], t[1]);
		}
	}

	private interface Shape2 {
		void draw(Graphics2D g, JComponent c, int w, int h);
	}

	private static Painter<JComponent> painter(Shape2 s) {
		return (g, c, w, h) -> {
			g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
			s.draw(g, c, w, h);
		};
	}

	private static void box(Graphics2D g, int x, int y, int w, int h, int arc, Color fill, Color line) {
		g.setColor(fill);
		g.fillRoundRect(x, y, w - 1, h - 1, arc, arc);
		if (line != null) {
			g.setColor(line);
			g.drawRoundRect(x, y, w - 1, h - 1, arc, arc);
		}
	}

	private static Color mix(Color a, Color b, double t) {
		return new Color((int)(a.getRed() + (b.getRed() - a.getRed())*t), (int)(a.getGreen() + (b.getGreen() - a.getGreen())*t), (int)(a.getBlue() + (b.getBlue() - a.getBlue())*t));
	}

	/** Disegno piatto per una chiave di Nimbus, per esempio "Button[Focused+MouseOver].backgroundPainter". */
	private static Painter<JComponent> flat(String key) {
		int open = key.lastIndexOf('['), close = key.lastIndexOf(']');
		if (open < 0) {
			return null;
		}
		String part = key.substring(0, open), kind = key.substring(close + 2);
		List<String> st = Arrays.asList(key.substring(open + 1, close).split("\\+"));
		boolean off = st.contains("Disabled"), over = st.contains("MouseOver"), down = st.contains("Pressed"), focus = st.contains("Focused"), on = st.contains("Selected");
		Color fill = off ? CARD : down ? BORDER : over ? new Color(0x35495A) : RAISED, line = focus ? ACCENT : off ? new Color(0x283946) : BORDER;
		boolean back = kind.equals("backgroundPainter"), front = kind.equals("foregroundPainter");
		if (part.equals("Button") && back) {
			boolean main = st.contains("Default");
			return painter((g, c, w, h) -> {
				boolean strong = !off && (main || c != null && c.getClientProperty("accent") != null);
				Color f = strong ? down ? mix(ACCENT, BACK, 0.25) : over ? mix(ACCENT, Color.WHITE, 0.25) : ACCENT : fill;
				box(g, 2, 2, w - 4, h - 4, 10, f, strong ? focus ? Color.WHITE : null : line);
			});
		}
		if (part.equals("ComboBox") && back || part.equals("ComboBox:\"ComboBox.renderer\"") && back && !on) {
			return painter((g, _, w, h) -> {
				if (part.equals("ComboBox")) {
					box(g, 2, 2, w - 4, h - 4, 10, fill, line);
				}
			});
		}
		if (part.startsWith("ComboBox:\"ComboBox.arrowButton\"") || part.startsWith("Spinner:\"Spinner.")) {
			boolean up = part.contains("previousButton"), next = part.contains("nextButton");
			return painter((g, _, w, h) -> {
				if (back && (up || next)) {
					g.setColor(fill);
					g.fillRect(0, next ? 2 : 0, w - 2, h - 2);
				} else if (front) {
					int x = w/2, y = h/2, d = next ? -1 : 1;
					g.setColor(off ? BORDER : MUTED);
					g.setStroke(new BasicStroke(1.6f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
					// la freccia dell'elenco a discesa viene poi ruotata da Swing di un quarto di giro
					int[] along = {-4, 0, 4}, tip = {-2*d, 2*d, -2*d}, px = new int[3], py = new int[3];
					for (int i = 0; i < 3; i++) {
						px[i] = up || next ? x + along[i] : x - tip[i];
						py[i] = up || next ? y + tip[i] : y + along[i];
					}
					g.drawPolyline(px, py, 3);
				}
			});
		}
		if ((part.equals("TextField") || part.equals("FormattedTextField") || part.contains("Spinner.formattedTextField")) && (back || kind.equals("borderPainter"))) {
			return painter((g, _, w, h) -> {
				if (back) {
					box(g, 2, 2, w - 4, h - 4, 8, off ? PANEL : BACK, line);
				}
			});
		}
		if ((part.equals("CheckBox") || part.equals("RadioButton")) && kind.equals("iconPainter")) {
			boolean round = part.equals("RadioButton");
			return painter((g, _, w, h) -> {
				int arc = round ? w : 6;
				box(g, 1, 1, w - 2, h - 2, arc, on ? off ? BORDER : ACCENT : off ? PANEL : BACK, focus ? Color.WHITE : off ? new Color(0x283946) : on ? ACCENT : new Color(0x567084));
				g.setColor(off ? PANEL : BACK);
				if (on && round) {
					g.fillOval(w/2 - 3, h/2 - 3, 6, 6);
				} else if (on) {
					g.setStroke(new BasicStroke(2f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
					g.drawPolyline(new int[] {w/2 - 4, w/2 - 1, w/2 + 4}, new int[] {h/2, h/2 + 3, h/2 - 3}, 3);
				}
			});
		}
		if (part.equals("RadioButtonMenuItem") && kind.equals("checkIconPainter")) {
			return painter((g, _, w, h) -> {
				g.setColor(over ? Color.WHITE : ACCENT);
				g.fillOval(w/2 - 4, h/2 - 4, 8, 8);
			});
		}
		if (part.equals("Slider:SliderTrack") && back) {
			return painter((g, _, w, h) -> {
				g.setColor(off ? RAISED : BORDER);
				g.fillRoundRect(3, h/2 - 2, w - 6, 4, 4, 4);
			});
		}
		if (part.equals("Slider:SliderThumb") && back) {
			return painter((g, _, w, h) -> {
				g.setColor(off ? BORDER : over || down ? mix(ACCENT, Color.WHITE, 0.3) : ACCENT);
				g.fillOval(1, 1, w - 3, h - 3);
			});
		}
		if (part.equals("ProgressBar") && (back || front)) {
			return painter((g, _, w, h) -> {
				g.setColor(back ? BACK : ACCENT);
				g.fillRoundRect(back ? 0 : 1, back ? 0 : 1, back ? w : w - 2, back ? h : h - 2, 8, 8);
			});
		}
		if (part.startsWith("ScrollBar:")) {
			return painter((g, _, w, h) -> {
				if (part.endsWith("ScrollBarTrack")) {
					g.setColor(LANE);
					g.fillRect(0, 0, w, h);
				} else if (part.endsWith("ScrollBarThumb")) {
					g.setColor(over || down ? new Color(0x5B7588) : new Color(0x40586A));
					g.fillRoundRect(2, 4, w - 4, h - 8, 8, 8);
				}
			});
		}
		if (part.startsWith("MenuBar") || part.startsWith("SplitPane") || part.equals("PopupMenu") || part.equals("ScrollPane") || part.startsWith("TableHeader") || part.equals("ToolTip")) {
			boolean head = part.startsWith("TableHeader"), chosen = part.equals("MenuBar:Menu") && on;
			return painter((g, _, w, h) -> {
				if (back) {
					g.setColor(chosen || head ? RAISED : part.equals("PopupMenu") || part.equals("ToolTip") ? CARD : PANEL);
					g.fillRect(0, 0, w, h);
				}
				if (part.equals("PopupMenu") || part.equals("ScrollPane") || part.equals("ToolTip")) {
					g.setColor(BORDER);
					g.drawRect(0, 0, w - 1, h - 1);
				}
			});
		}
		return null;
	}

	public static void main(String[] args) {
		if (!System.getProperty("os.name").startsWith("Windows")) {
			System.setProperty("awt.useSystemAAFontSettings", "on");
		}
		SwingUtilities.invokeLater(() -> {
			look();
			AudioEditor editor = new AudioEditor();
			editor.setVisible(true);
			List<File> files = new ArrayList<>();
			for (String s : args) {
				files.add(new File(s));
			}
			editor.openFiles(files);
		});
	}
}