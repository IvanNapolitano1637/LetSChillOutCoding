import java.awt.*;
import java.awt.datatransfer.DataFlavor;
import java.awt.event.*;
import java.awt.font.TextLayout;
import java.awt.geom.*;
import java.awt.image.BufferedImage;
import java.awt.image.DataBufferByte;
import java.io.*;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.List;
import java.util.concurrent.*;
import java.util.function.*;
import java.util.prefs.Preferences;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import javax.imageio.ImageIO;
import javax.sound.sampled.*;
import javax.swing.*;
import javax.swing.Timer;
import javax.swing.border.AbstractBorder;
import javax.swing.border.Border;
import javax.swing.event.ChangeListener;
import javax.swing.table.AbstractTableModel;

/**
 * Editor video con interfaccia grafica, in un solo file e senza librerie Java esterne.
 * Avvio: java VideoEditor.java (Java 22 o successivo). Serve FFmpeg installato nel computer.
 * I file originali non vengono mai toccati: le modifiche sono un elenco di istruzioni, eseguite solo quando si salva.
 */
public class VideoEditor extends JFrame {

	private static final long serialVersionUID = 6120938475610293847L;

	// ==================== Lavori lunghi: avanzamento e interruzione ====================

	static final class Job {
		static volatile boolean cancelled;
		static volatile double progress = -1;
		static volatile String note = "";

		static void check() {
			if (cancelled) {
				throw new CancellationException();
			}
		}

		static void step(double value) {
			check();
			progress = value;
		}
	}

	// ==================== FFmpeg ====================

	static final class NoFfmpeg extends IOException {
		private static final long serialVersionUID = 4402918375610283746L;

		NoFfmpeg() {
			super("Per lavorare con i video serve FFmpeg.");
		}
	}

	static final class Tool {
		static final Preferences PREFS = Preferences.userRoot().node("videoeditor");
		static final Set<Process> LIVE = ConcurrentHashMap.newKeySet();
		static volatile String ffmpeg = findFfmpeg();

		static {
			Runtime.getRuntime().addShutdownHook(new Thread(() -> LIVE.forEach(Process::destroyForcibly)));
		}

		static String findFfmpeg() {
			String exe = System.getProperty("os.name").startsWith("Windows") ? "ffmpeg.exe" : "ffmpeg";
			String local = String.valueOf(System.getenv("LOCALAPPDATA"));
			String[] places = {
				PREFS.get("ffmpeg", ""), Preferences.userRoot().node("audioeditor").get("ffmpeg", ""), exe, new File(exe).getAbsolutePath(), new File("bin", exe).getAbsolutePath(),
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

		/** ffprobe viene installato insieme a ffmpeg, nella stessa cartella: servono tutti e due. */
		static String probe(String ffmpeg) {
			File f = new File(ffmpeg);
			String name = f.getName().replaceFirst("(?i)ffmpeg", "ffprobe");
			return f.getParent() == null ? name : new File(f.getParent(), name).getPath();
		}

		static boolean works(String path) {
			try {
				return run(path, "-hide_banner", "-version").contains("ffmpeg version") && run(probe(path), "-hide_banner", "-version").contains("ffprobe version");
			} catch (IOException e) {
				return false;
			}
		}

		static String need() throws NoFfmpeg {
			if (ffmpeg == null) {
				throw new NoFfmpeg();
			}
			return ffmpeg;
		}

		/** Avvia un processo di cui interessa solo quello che scrive sulla propria uscita. */
		static Process start(List<String> cmd, boolean quiet) throws IOException {
			ProcessBuilder b = new ProcessBuilder(cmd);
			if (quiet) {
				b.redirectError(ProcessBuilder.Redirect.DISCARD);
			}
			Process p = b.start();
			LIVE.add(p);
			p.onExit().thenRun(() -> LIVE.remove(p));
			return p;
		}

		/** Esegue un comando breve e restituisce tutto il testo che ha scritto. */
		static String run(String... cmd) throws IOException {
			Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
			LIVE.add(p);
			try {
				p.getOutputStream().close();
				String text = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
				p.waitFor();
				return text;
			} catch (InterruptedException e) {
				throw new IOException("Operazione interrotta.");
			} finally {
				LIVE.remove(p);
				p.destroyForcibly();
			}
		}

		static Thread drain(InputStream in, StringBuffer into) {
			return daemon("drain", () -> {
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
		}

		static String shorten(StringBuffer s) {
			return s.length() > 600 ? s.substring(0, 600) + "…" : s.toString();
		}
	}

	static Thread daemon(String name, Runnable r) {
		Thread t = new Thread(r, name);
		t.setDaemon(true);
		t.start();
		return t;
	}

	static int clamp(int v, int lo, int hi) {
		return Math.max(lo, Math.min(hi, v));
	}

	static int even(double v) {
		return Math.max(2, 2*(int)Math.round(v/2));
	}

	static String num(double v) {
		return String.format(Locale.ROOT, "%.6f", v);
	}

	/** La frequenza dei fotogrammi come la vuole FFmpeg: 29,97 è in realtà 30000/1001. */
	static String rate(double fps) {
		double up = fps*1.001;
		return Math.abs(up - Math.rint(up)) < 1e-3 && Math.abs(fps - Math.rint(fps)) > 1e-3 ? Math.round(up)*1000 + "/1001" : num(fps);
	}

	// ==================== File di partenza ====================

	/** Un file da cui si prendono immagini o suoni, con le sue caratteristiche. Non viene mai modificato. */
	static final class Media implements Serializable {
		private static final long serialVersionUID = 1L;
		static final int PEAKS = 100;
		static final double[] COMMON = {24000/1001.0, 24, 25, 30000/1001.0, 30, 48, 50, 60000/1001.0, 60, 100, 120, 240};
		private static final ExecutorService WORKERS = new ThreadPoolExecutor(2, 2, 0, TimeUnit.SECONDS, new LinkedBlockingDeque<Runnable>() {
			private static final long serialVersionUID = 8120394857102938475L;

			// l'ultima richiesta passa davanti: è quella che si sta guardando
			@Override
			public boolean offer(Runnable r) {
				return offerFirst(r);
			}
		}, r -> {
			Thread t = new Thread(r, "thumbs");
			t.setDaemon(true);
			return t;
		});
		final File file;
		int w, h, video = -1, audio = -1;
		double seconds, fps = 25;
		boolean picture, untagged, hdr;
		String codec = "", sound = "";
		transient File still;
		transient Map<Long, BufferedImage> thumbs;
		transient volatile byte[] peaks;

		private Media(File file) {
			this.file = file;
			thumbs = new ConcurrentHashMap<>();
		}

		private void readObject(ObjectInputStream in) throws IOException, ClassNotFoundException {
			in.defaultReadObject();
			thumbs = new ConcurrentHashMap<>();
		}

		static Media open(File f) throws IOException {
			String ffmpeg = Tool.need();
			if (!f.isFile()) {
				throw new IOException("File non trovato: " + f);
			}
			Media m = new Media(f.getAbsoluteFile());
			m.picture = f.getName().toLowerCase().matches(".*\\.(png|jpe?g|webp|bmp|tiff?|heic|avif)");
			Map<String, String> v = probe(f, m.picture ? m.still() : f);
			for (int i = 0; v.containsKey("streams.stream." + i + ".codec_type"); i++) {
				String k = "streams.stream." + i + ".", type = v.get(k + "codec_type");
				if (type.equals("video") && m.video < 0 && !"1".equals(v.get(k + "disposition.attached_pic"))) {
					m.readVideo(v, k);
				} else if (type.equals("audio") && m.audio < 0) {
					m.audio = (int)number(v.get(k + "index"), 0);
					m.sound = v.getOrDefault(k + "codec_name", "");
				}
			}
			if (m.video < 0 && m.audio < 0) {
				throw new IOException("\"" + f.getName() + "\" non contiene né video né audio leggibili.");
			}
			m.seconds = m.picture ? 5 : number(v.get("format.duration"), 0);
			if (m.seconds <= 0) {
				// certi file registrati dal browser non dichiarano la durata: si conta leggendoli
				Matcher t = Pattern.compile("out_time=(\\d+):(\\d+):([\\d.]+)").matcher(Tool.run(ffmpeg, "-nostdin", "-v", "error", "-i", f.getPath(), "-c", "copy", "-progress", "-", "-f", "null", "-"));
				while (t.find()) {
					m.seconds = Integer.parseInt(t.group(1))*3600 + Integer.parseInt(t.group(2))*60 + Double.parseDouble(t.group(3));
				}
			}
			if (m.seconds <= 0) {
				throw new IOException("Non riesco a capire la durata di \"" + f.getName() + "\".");
			}
			return m;
		}

		private static Map<String, String> probe(File f, File real) throws IOException {
			String text = Tool.run(Tool.probe(Tool.need()), "-v", "error", "-show_entries", "format=duration:stream=index,codec_type,codec_name,width,height,sample_aspect_ratio,avg_frame_rate,r_frame_rate,color_transfer,color_space"
				+ ":stream_tags=rotate:stream_side_data=rotation:stream_disposition=attached_pic", "-of", "flat", real.getPath());
			Map<String, String> v = new HashMap<>();
			StringBuffer other = new StringBuffer();
			for (String line : text.split("\\R")) {
				int eq = line.indexOf('=');
				if (eq > 0 && line.matches("(streams|format)\\..*")) {
					v.put(line.substring(0, eq), line.substring(eq + 1).replaceAll("^\"|\"$", ""));
				} else {
					other.append(line).append('\n');
				}
			}
			if (!v.containsKey("streams.stream.0.codec_type")) {
				throw new IOException("Non riesco a leggere \"" + f.getName() + "\".\n" + Tool.shorten(other));
			}
			return v;
		}

		private void readVideo(Map<String, String> v, String k) {
			video = (int)number(v.get(k + "index"), 0);
			codec = v.getOrDefault(k + "codec_name", "");
			double width = number(v.get(k + "width"), 640), height = number(v.get(k + "height"), 360), sar = ratio(v.get(k + "sample_aspect_ratio"), ':');
			width *= sar > 0 ? sar : 1;
			double turn = number(v.get(k + "tags.rotate"), 0);
			for (int i = 0; i < 6; i++) {
				turn = number(v.get(k + "side_data_list.side_data." + i + ".rotation"), turn);
			}
			boolean side = Math.abs(Math.round(turn/90))%2 == 1;
			w = even(side ? height : width);
			h = even(side ? width : height);
			double average = ratio(v.get(k + "avg_frame_rate"), '/'), base = ratio(v.get(k + "r_frame_rate"), '/');
			fps = average > 0.5 && average <= 250 ? average : base > 0.5 && base <= 250 ? base : 25;
			for (double c : COMMON) {
				fps = Math.abs(fps - c) < c*0.0004 || Math.abs(fps - c) < c*0.01 && Math.abs(base - c) < c*0.0004 ? c : fps;
			}
			untagged = height >= 720 && !v.getOrDefault(k + "color_space", "unknown").matches("(bt|smpte|gbr|ycgco|fcc).*");
			hdr = v.getOrDefault(k + "color_transfer", "").matches("smpte2084|arib-std-b67");
		}

		private static double number(String s, double other) {
			try {
				return s == null ? other : Double.parseDouble(s);
			} catch (NumberFormatException e) {
				return other;
			}
		}

		private static double ratio(String s, char by) {
			int at = s == null ? -1 : s.indexOf(by);
			double low = at < 0 ? 0 : number(s.substring(at + 1), 0);
			return low == 0 ? 0 : number(s.substring(0, at), 0)/low;
		}

		/** Il file che FFmpeg deve leggere: per le foto è una copia PNG, uguale per tutti i formati. */
		synchronized File still() throws IOException {
			if (!picture) {
				return file;
			}
			if (still == null || !still.isFile()) {
				File t = File.createTempFile("foto", ".png");
				t.deleteOnExit();
				String text = Tool.run(Tool.need(), "-y", "-nostdin", "-v", "error", "-i", file.getPath(), "-frames:v", "1", "-vf", "scale=w='min(3840,iw)':h=-1", t.getPath());
				if (t.length() == 0) {
					throw new IOException("Non riesco a leggere \"" + file.getName() + "\".\n" + Tool.shorten(new StringBuffer(text)));
				}
				still = t;
			}
			return still;
		}

		/** Miniatura per la striscia: se manca la prepara in secondo piano e poi avvisa. */
		BufferedImage thumb(double at, double step, Runnable done) {
			double grid = Math.pow(2, Math.floor(Math.log(Math.max(0.05, step))/Math.log(2)));
			double t = picture ? 0 : Math.max(0, Math.min(seconds - 0.2, Math.floor(at/grid)*grid));
			long key = Math.round(t*1000);
			BufferedImage im = thumbs.get(key);
			if (im == null) {
				BufferedImage empty = new BufferedImage(1, 1, BufferedImage.TYPE_3BYTE_BGR);
				if (thumbs.putIfAbsent(key, empty) == null) {
					WORKERS.execute(() -> {
						try {
							int tall = 72, wide = even((double)tall*w/h);
							Piece p = new Piece(this, t, 1);
							BufferedImage out = new BufferedImage(wide, tall, BufferedImage.TYPE_3BYTE_BGR);
							try (PieceVideo v = new PieceVideo(p, wide, tall, 25, 25, 0)) {
								v.read(bytes(out));
							}
							thumbs.put(key, out);
							SwingUtilities.invokeLater(done);
						} catch (IOException e) {
							// miniatura non disponibile: resta lo sfondo
						}
					});
				}
				return null;
			}
			return im.getWidth() == 1 ? null : im;
		}

		/** Volume del suono, 100 valori al secondo, letto in secondo piano. */
		void listen(Runnable done) {
			if (audio < 0 || peaks != null) {
				return;
			}
			byte[] all = peaks = new byte[(int)(seconds*PEAKS) + PEAKS];
			daemon("peaks", () -> {
				try {
					Process p = Tool.start(Arrays.asList(Tool.need(), "-nostdin", "-v", "quiet", "-i", file.getPath(), "-map", "0:" + audio, "-af", "aresample=8000:async=1:first_pts=0", "-ac", "1", "-f", "s16le", "-"), true);
					byte[] buf = new byte[2*8000/PEAKS];
					try (InputStream in = new BufferedInputStream(p.getInputStream(), 1<<16)) {
						for (int i = 0; i < all.length && in.readNBytes(buf, 0, buf.length) == buf.length; i++) {
							int top = 0;
							for (int k = 0; k < buf.length; k += 2) {
								top = Math.max(top, Math.abs(buf[k]&255|buf[k + 1]<<8));
							}
							all[i] = (byte)(top>>8);
							if (i%20000 == 0) {
								SwingUtilities.invokeLater(done);
							}
						}
					} finally {
						p.destroyForcibly();
					}
					SwingUtilities.invokeLater(done);
				} catch (IOException e) {
					// senza forma d'onda si lavora lo stesso
				}
			});
		}

		float loud(double from, double to) {
			byte[] all = peaks;
			int top = 0;
			if (all != null) {
				for (int i = Math.max(0, (int)(from*PEAKS)), e = Math.min(all.length - 1, (int)(to*PEAKS)); i <= e; i++) {
					top = Math.max(top, all[i]);
				}
			}
			return top/127f;
		}
	}

	static byte[] bytes(BufferedImage im) {
		return ((DataBufferByte)im.getRaster().getDataBuffer()).getData();
	}

	// ==================== Il montaggio: pezzi, elementi aggiunti, filmato ====================

	/** Un pezzo di file con le modifiche da applicargli. Le coordinate del quadro sono frazioni: 0 = inizio, 1 = fine. */
	static final class Piece implements Serializable, Cloneable {
		private static final long serialVersionUID = 1L;
		Media media;
		double in, speed = 1, x, y, w = 1, h = 1, gain0 = 1, gain1 = 1, light0 = 1, light1 = 1, mix0, mix1;
		int frames, turns, bright, contrast, color, warm, sharp;
		boolean keepPitch = true, reversed, flip, clean;
		Piece mix;

		/** media nullo = schermo nero e silenzio. */
		Piece(Media media, double in, int frames) {
			this.media = media;
			this.in = in;
			this.frames = frames;
		}

		/** Una copia modificata; in una dissolvenza incrociata la modifica vale per tutti e due i video. */
		Piece with(Consumer<Piece> change) {
			try {
				Piece p = (Piece)clone();
				change.accept(p);
				p.mix = mix == null ? null : mix.with(change);
				return p;
			} catch (CloneNotSupportedException e) {
				throw new AssertionError(e);
			}
		}

		Piece cut(int from, int to, double fps) {
			return from == 0 && to == frames ? this : with(p -> {
				double a = (double)from/p.frames, b = (double)to/p.frames;
				double g = p.gain1 - p.gain0, l = p.light1 - p.light0, m = p.mix1 - p.mix0;
				p.in += (p.reversed ? p.frames - to : from)/fps*p.speed;
				p.gain1 = p.gain0 + g*b;
				p.gain0 += g*a;
				p.light1 = p.light0 + l*b;
				p.light0 += l*a;
				p.mix1 = p.mix0 + m*b;
				p.mix0 += m*a;
				p.frames = to - from;
			});
		}

		/** Vero se q continua p senza salti né differenze: allora i due pezzi si possono riunire. */
		static boolean follows(Piece p, Piece q, double fps) {
			boolean same = p.media == q.media && p.speed == q.speed && p.keepPitch == q.keepPitch && p.reversed == q.reversed && p.clean == q.clean;
			double gap = p.media != null && p.media.picture || p.media == null ? 0 : p.reversed ? q.in + q.frames/fps*q.speed - p.in : p.in + p.frames/fps*p.speed - q.in;
			return same && Math.abs(gap) < 1e-3;
		}

		static boolean joins(Piece p, Piece q, double fps) {
			return follows(p, q, fps) && p.mix == null && q.mix == null && p.x == q.x && p.y == q.y && p.w == q.w && p.h == q.h && p.flip == q.flip && p.turns == q.turns
				&& p.bright == q.bright && p.contrast == q.contrast && p.color == q.color && p.warm == q.warm && p.sharp == q.sharp
				&& p.gain0 == p.gain1 && p.gain1 == q.gain0 && q.gain0 == q.gain1 && p.light0 == p.light1 && p.light1 == q.light0 && q.light0 == q.light1;
		}

		/** Mette l'immagine nel quadro: intera con bande nere, oppure a riempire tagliando i bordi. */
		void fit(int width, int height, boolean fill) {
			if (media == null || media.video < 0) {
				return;
			}
			double own = turns%2 == 0 ? (double)media.w/media.h : (double)media.h/media.w, k = own*height/width;
			boolean wide = fill ? k < 1 : k > 1;
			w = Math.abs(k - 1) < 0.004 || wide ? 1 : k;
			h = Math.abs(k - 1) < 0.004 || !wide ? 1 : 1/k;
			x = (1 - w)/2;
			y = (1 - h)/2;
		}

		void turn() {
			turns = (turns + 1)%4;
		}

		void mirror() {
			flip = !flip;
			turns = (4 - turns)%4;
		}

		double source(double frame, double fps) {
			return in + (reversed ? frames - frame : frame)/fps*speed;
		}
	}

	enum Kind {
		TEXT("Scritta", 0x7E6BD6), IMAGE("Immagine", 0x3D8FD1), VIDEO("Video nel video", 0xC2577E), BLUR("Zona sfocata", 0x6D7F8C), SOUND("Musica", 0x3E9B62);

		final String label;
		final Color tint;

		Kind(String label, int rgb) {
			this.label = label;
			tint = new Color(rgb);
		}
	}

	/** Un elemento aggiunto sopra il video, dal fotogramma start (compreso) a end (escluso). x e y sono il centro. */
	static final class Extra implements Serializable, Cloneable {
		private static final long serialVersionUID = 1L;
		static final String[] STYLES = {"Contorno scuro", "Riquadro scuro", "Solo testo"};
		final Kind kind;
		int start, end, rgb = 0xFFFFFF, style;
		double x = 0.5, y = 0.5, w = 0.3, h = 0.3, in, volume, fade;
		String text = "", font = Font.SANS_SERIF;
		boolean loop;
		Media media;
		Movie movie;

		Extra(Kind kind, int start, int end) {
			this.kind = kind;
			this.start = start;
			this.end = end;
		}

		Extra with(Consumer<Extra> change) {
			try {
				Extra e = (Extra)clone();
				change.accept(e);
				return e;
			} catch (CloneNotSupportedException e) {
				throw new AssertionError(e);
			}
		}

		String title() {
			return kind == Kind.TEXT ? text.replaceAll("\\s+", " ") : media != null ? media.file.getName() : kind.label;
		}

		/** Quanto si vede (o si sente) l'elemento, da 0 a 1, contando le sue dissolvenze. */
		double level(double frame, double fps) {
			double d = Math.min(fade, (end - start)/fps/2);
			return d <= 0 ? 1 : Math.max(0, Math.min(1, Math.min(frame - start, end - frame)/fps/d));
		}
	}

	/** Il montaggio di un video, immutabile: ogni modifica ne crea uno nuovo, così annullare è immediato. */
	static final class Movie implements Serializable {
		private static final long serialVersionUID = 1L;
		final ArrayList<Piece> pieces = new ArrayList<>();
		final ArrayList<Extra> extras = new ArrayList<>();
		final int[] starts;
		final int length, w, h;
		final double fps;

		Movie(List<Piece> parts, List<Extra> added, int w, int h, double fps) {
			this.w = w;
			this.h = h;
			this.fps = fps;
			for (Piece p : parts) {
				Piece last = pieces.isEmpty() ? null : pieces.get(pieces.size() - 1);
				if (p.frames > 0 && last != null && Piece.joins(last, p, fps)) {
					pieces.set(pieces.size() - 1, last.with(q -> {
						q.in = Math.min(q.in, p.in);
						q.frames += p.frames;
					}));
				} else if (p.frames > 0) {
					pieces.add(p);
				}
			}
			starts = new int[pieces.size()];
			long at = 0;
			for (int i = 0; i < starts.length; i++) {
				starts[i] = (int)at;
				at += pieces.get(i).frames;
			}
			if (at > Integer.MAX_VALUE/2) {
				throw new IllegalArgumentException("Il risultato sarebbe troppo lungo.");
			}
			length = (int)at;
			for (Extra e : added) {
				int s = clamp(e.start, 0, length), t = clamp(e.end, 0, length);
				if (t > s) {
					extras.add(s == e.start && t == e.end ? e : e.with(q -> {
						q.start = s;
						q.end = t;
					}));
				}
			}
		}

		static Movie of(Media m) {
			double k = m.picture ? Math.min(1, 1920.0/Math.max(m.w, m.h)) : 1, fps = m.picture ? 30 : m.fps;
			return new Movie(List.of(new Piece(m, 0, Math.max(1, (int)Math.round(m.seconds*fps)))), List.of(), even(m.w*k), even(m.h*k), fps);
		}

		double seconds() {
			return length/fps;
		}

		int pieceAt(int frame) {
			int i = Arrays.binarySearch(starts, frame);
			return i >= 0 ? i : -i - 2;
		}

		List<Piece> cut(int from, int to) {
			List<Piece> out = new ArrayList<>();
			for (int i = 0; i < starts.length; i++) {
				int a = Math.max(from, starts[i]), b = Math.min(to, starts[i] + pieces.get(i).frames);
				if (a < b) {
					out.add(pieces.get(i).cut(a - starts[i], b - starts[i], fps));
				}
			}
			return out;
		}

		Movie slice(int from, int to) {
			List<Extra> out = new ArrayList<>();
			for (Extra e : extras) {
				if (e.end > from && e.start < to) {
					out.add(e.with(q -> {
						q.in += Math.max(0, from - q.start)/fps;
						q.start = Math.max(0, q.start - from);
						q.end = Math.min(to, q.end) - from;
					}));
				}
			}
			return new Movie(cut(from, to), out, w, h, fps);
		}

		/** Mette "other" al posto del tratto [from, to): serve per eliminare, inserire e cambiare velocità. */
		Movie replace(int from, int to, Movie other) {
			List<Piece> parts = cut(0, from);
			parts.addAll(other.pieces);
			parts.addAll(cut(to, length));
			List<Extra> out = new ArrayList<>();
			for (Extra e : extras) {
				out.add(e.with(q -> {
					q.in += other.length == 0 && q.start > from && q.start < to ? (to - q.start)/fps : 0;
					q.start = q.start < from ? q.start : moved(q.start, from, to, other.length);
					q.end = q.end <= from ? q.end : moved(q.end, from, to, other.length);
				}));
			}
			for (Extra e : other.extras) {
				out.add(e.with(q -> {
					q.start += from;
					q.end += from;
				}));
			}
			return new Movie(parts, out, w, h, fps);
		}

		private static int moved(int t, int from, int to, int size) {
			return t >= to ? t - to + from + size : from + (int)Math.round((double)(t - from)*size/(to - from));
		}

		/** Modifica i pezzi di un tratto; la funzione riceve il pezzo e il fotogramma in cui comincia. */
		Movie map(int from, int to, ObjIntConsumer<Piece> change) {
			List<Piece> parts = cut(0, from);
			int at = from;
			for (Piece p : cut(from, to)) {
				int start = at;
				parts.add(p.with(q -> change.accept(q, start)));
				at += p.frames;
			}
			parts.addAll(cut(to, length));
			return new Movie(parts, extras, w, h, fps);
		}

		Movie withExtras(List<Extra> list) {
			return new Movie(pieces, list, w, h, fps);
		}

		Movie speed(int from, int to, double speed, boolean keepPitch) {
			List<Piece> parts = new ArrayList<>();
			for (Piece p : cut(from, to)) {
				parts.add(p.with(q -> {
					q.frames = Math.max(1, (int)Math.round(q.frames/speed));
					q.speed *= q.media != null && q.media.picture ? 1 : speed;
					q.keepPitch = keepPitch;
				}));
			}
			return replace(from, to, new Movie(parts, List.of(), w, h, fps));
		}

		Movie reverse(int from, int to) {
			List<Piece> parts = new ArrayList<>();
			for (Piece p : cut(from, to)) {
				parts.add(0, p.with(q -> {
					double g = q.gain0, l = q.light0, m = q.mix0;
					q.reversed = !q.reversed;
					q.gain0 = q.gain1;
					q.gain1 = g;
					q.light0 = q.light1;
					q.light1 = l;
					q.mix0 = q.mix1;
					q.mix1 = m;
				}));
			}
			Movie back = new Movie(parts, List.of(), w, h, fps);
			List<Piece> all = cut(0, from);
			all.addAll(back.pieces);
			all.addAll(cut(to, length));
			return new Movie(all, extras, w, h, fps);
		}

		/** Compare (rise) o svanisce poco a poco, immagine e suono insieme. */
		Movie fade(int from, int to, boolean rise) {
			double size = to - from;
			return map(from, to, (p, at) -> {
				double a = (at - from)/size, b = (at + p.frames - from)/size;
				p.light0 *= rise ? a : 1 - a;
				p.gain0 *= rise ? a : 1 - a;
				p.light1 *= rise ? b : 1 - b;
				p.gain1 *= rise ? b : 1 - b;
			});
		}

		/** Cambia l'inquadratura: tiene il rettangolo indicato, che può anche uscire dal quadro (bande nere). */
		Movie crop(double cx, double cy, double cw, double ch, int width, int height) {
			List<Piece> parts = new ArrayList<>();
			pieces.forEach(p -> parts.add(p.with(q -> {
				q.x = (q.x - cx)/cw;
				q.y = (q.y - cy)/ch;
				q.w /= cw;
				q.h /= ch;
			})));
			List<Extra> out = new ArrayList<>();
			extras.forEach(e -> out.add(e.with(q -> {
				q.x = (q.x - cx)/cw;
				q.y = (q.y - cy)/ch;
				q.w /= cw;
				q.h /= ch;
			})));
			return new Movie(parts, out, width, height, fps);
		}

		/** Porta il filmato in un quadro di un'altra misura, senza deformare le immagini. */
		Movie frame(int width, int height, boolean fill) {
			double k = (double)w/h*height/width;
			boolean bars = fill ? k > 1 : k < 1;
			double cw = Math.abs(k - 1) < 0.004 || !bars ? 1 : 1/k, ch = Math.abs(k - 1) < 0.004 || bars ? 1 : k;
			return crop((1 - cw)/2, (1 - ch)/2, cw, ch, width, height);
		}

		Movie turn() {
			List<Piece> parts = new ArrayList<>();
			pieces.forEach(p -> parts.add(p.with(q -> {
				double x = q.x, w0 = q.w;
				q.x = 1 - q.y - q.h;
				q.y = x;
				q.w = q.h;
				q.h = w0;
				q.turn();
			})));
			List<Extra> out = new ArrayList<>();
			extras.forEach(e -> out.add(e.with(q -> {
				double x = q.x;
				q.x = 1 - q.y;
				q.y = x;
				q.w *= (double)w/h;
				q.h *= (double)h/w;
			})));
			return new Movie(parts, out, h, w, fps);
		}

		/** Porta il filmato alla misura e ai fotogrammi al secondo di un altro, per poterli unire. */
		Movie conform(int width, int height, double rate) {
			Movie m = width == w && height == h ? this : frame(width, height, false);
			if (rate == fps) {
				return m;
			}
			List<Piece> parts = new ArrayList<>();
			int total = (int)Math.round(m.length*rate/fps);
			for (int i = 0; i < m.pieces.size(); i++) {
				int from = (int)Math.round(m.starts[i]*rate/fps), to = i + 1 < m.pieces.size() ? (int)Math.round(m.starts[i + 1]*rate/fps) : Math.max(1, total);
				parts.add(m.pieces.get(i).with(q -> q.frames = to - from));
			}
			List<Extra> out = new ArrayList<>();
			m.extras.forEach(e -> out.add(e.with(q -> {
				q.start = (int)Math.round(q.start*rate/fps);
				q.end = (int)Math.round(q.end*rate/fps);
			})));
			return new Movie(parts, out, width, height, rate);
		}

		/** Mette i filmati uno dopo l'altro. cross = secondi di passaggio; dark = passando dal nero invece che sovrapponendo. */
		static Movie join(List<Movie> list, double cross, boolean dark) {
			Movie all = list.get(0);
			for (int i = 1; i < list.size(); i++) {
				Movie b = list.get(i).conform(all.w, all.h, all.fps);
				int d = Math.min((int)Math.round(cross*all.fps), Math.min(list.get(i - 1).conform(all.w, all.h, all.fps).length, b.length)/2);
				if (d > 0 && dark) {
					all = all.fade(all.length - d, all.length, false);
					b = b.fade(0, d, true);
				} else if (d > 0) {
					all = overlap(all, b, d);
					continue;
				}
				all = all.replace(all.length, all.length, b);
			}
			return all;
		}

		/** Dissolvenza incrociata: sugli ultimi d fotogrammi di a compaiono poco a poco i primi di b. */
		private static Movie overlap(Movie a, Movie b, int d) {
			int at = a.length - d, from = 0;
			TreeSet<Integer> edges = new TreeSet<>(List.of(d));
			IntStream.concat(Arrays.stream(a.starts).map(s -> s - at), Arrays.stream(b.starts)).filter(s -> s > 0 && s < d).forEach(edges::add);
			List<Piece> parts = a.cut(0, at);
			for (int to : edges) {
				Piece p = a.cut(at + from, at + to).get(0).with(_ -> {
				});
				Piece last = p;
				while (last.mix != null) {
					last = last.mix;
				}
				last.mix = b.cut(from, to).get(0);
				last.mix0 = (double)from/d;
				last.mix1 = (double)to/d;
				parts.add(p);
				from = to;
			}
			parts.addAll(b.cut(d, b.length));
			List<Extra> out = new ArrayList<>(a.extras);
			b.extras.forEach(e -> out.add(e.with(q -> {
				q.start += at;
				q.end += at;
			})));
			return new Movie(parts, out, a.w, a.h, a.fps);
		}

		/** I filmati si vedono insieme, ciascuno in una casella, con tutti i loro suoni. */
		static Movie grid(List<Movie> list) {
			Movie first = list.get(0);
			int n = list.size(), cols = (int)Math.ceil(Math.sqrt(n)), rows = (n + cols - 1)/cols;
			double k = Math.min(1, Math.min(1920.0/(first.w*cols), 1920.0/(first.h*rows)));
			int width = even(first.w*cols*k), height = even(first.h*rows*k);
			double secs = list.stream().mapToDouble(Movie::seconds).max().getAsDouble();
			List<Extra> out = new ArrayList<>();
			for (int i = 0; i < n; i++) {
				Movie m = list.get(i);
				Extra e = new Extra(Kind.VIDEO, 0, (int)Math.round(m.seconds()*first.fps));
				double cell = Math.min((double)width/cols/m.w, (double)height/rows/m.h);
				e.movie = m;
				e.w = cell*m.w/width;
				e.h = cell*m.h/height;
				e.x = (i%cols + 0.5)/cols;
				e.y = (i/cols + 0.5)/rows;
				out.add(e);
			}
			return new Movie(List.of(new Piece(null, 0, (int)Math.round(secs*first.fps))), out, width, height, first.fps);
		}

		/** Tutti i file da cui il filmato prende qualcosa. */
		Set<Media> sources() {
			Set<Media> out = new LinkedHashSet<>();
			for (Piece p : pieces) {
				for (Piece q = p; q != null; q = q.mix) {
					out.add(q.media);
				}
			}
			for (Extra e : extras) {
				out.add(e.media);
				if (e.movie != null) {
					out.addAll(e.movie.sources());
				}
			}
			out.remove(null);
			return out;
		}

		boolean hasSound() {
			for (Piece p : pieces) {
				for (Piece q = p; q != null; q = q.mix) {
					if (q.media != null && q.media.audio >= 0 && q.gain0 + q.gain1 > 0) {
						return true;
					}
				}
			}
			return extras.stream().anyMatch(e -> e.kind == Kind.SOUND || e.movie != null && e.volume > -80 && e.movie.hasSound());
		}

		/** Il pezzo di file, se il filmato è solo un taglio senza nessun'altra modifica; altrimenti null. */
		Piece untouched() {
			Piece p = pieces.get(0), q = new Piece(p.media, p.in, 1);
			boolean ok = pieces.size() == 1 && extras.isEmpty() && p.media != null && !p.media.picture && p.media.w == w && p.media.h == h;
			return ok && Piece.joins(p, q.with(o -> o.in += p.frames/fps), fps) && p.light0 == 1 && p.gain0 == 1 ? p : null;
		}
	}

	// ==================== Lettura delle immagini ====================

	/** I fotogrammi di un pezzo, già ridotti, orientati e ritoccati. */
	static final class PieceVideo implements Closeable {
		/** Senza queste opzioni FFmpeg converte i colori più in fretta, ma scurisce un poco l'immagine. */
		static final String EXACT = ":flags=bicubic+accurate_rnd+full_chroma_int";
		private final Piece p;
		private final int w, h, size;
		private final double fps, rate, local;
		private final PieceVideo mix;
		private final byte[] over;
		private final Deque<byte[]> back = new ArrayDeque<>();
		private long at;
		private Process process;
		private InputStream in;
		private byte[] held, spare;
		private boolean seen;

		/** rate = fotogrammi al secondo richiesti; local = secondi già passati dall'inizio del pezzo. */
		PieceVideo(Piece p, int w, int h, double fps, double rate, double local) throws IOException {
			this.p = p;
			this.w = w;
			this.h = h;
			this.fps = fps;
			this.rate = rate;
			this.local = local;
			size = 3*w*h;
			held = new byte[size];
			spare = new byte[size];
			if (visible() && !p.reversed) {
				open(p.source(local*fps, fps), (p.frames/fps - local)*p.speed, 0);
			}
			mix = p.mix == null ? null : new PieceVideo(p.mix, w, h, fps, rate, local);
			over = mix == null ? null : new byte[size];
		}

		private boolean visible() {
			return p.media != null && p.media.video >= 0 && p.x < 1 && p.y < 1 && p.x + p.w > 0 && p.y + p.h > 0;
		}

		private void open(double from, double secs, double early) throws IOException {
			List<String> cmd = new ArrayList<>(Arrays.asList(Tool.need(), "-nostdin", "-v", "quiet"));
			// si parte mezzo fotogramma prima, altrimenti un arrotondamento può far saltare quello giusto
			double start = p.media.picture ? 0 : Math.max(0, from - 0.5/p.media.fps - early);
			if (!p.media.picture) {
				cmd.addAll(Arrays.asList("-ss", num(start), "-t", num(secs + from - start + 2/p.media.fps + 2*p.speed/rate)));
			}
			String time = p.media.picture ? "" : "setpts=(PTS-" + num(early > 0 ? 0 : from - start) + "/TB)/" + num(p.speed) + ",fps=fps=" + rate(rate) + ":start_time=0,";
			cmd.addAll(Arrays.asList("-i", p.media.still().getPath(), "-map", "0:" + p.media.video, "-an", "-sn", "-vf", time + picture(), "-f", "rawvideo", "-pix_fmt", "bgr24", "-"));
			process = Tool.start(cmd, true);
			in = process.getInputStream();
		}

		/** I filtri di FFmpeg che portano l'immagine del file al suo posto nel quadro. */
		private String picture() {
			StringBuilder f = new StringBuilder();
			if (p.media.untagged) {
				f.append("setparams=colorspace=bt709,");
			}
			if (p.media.hdr && Hdr.READY) {
				f.append("zscale=t=linear:npl=203,format=gbrpf32le,zscale=p=bt709,tonemap=hable:desat=0,zscale=t=bt709:m=bt709:r=tv,format=yuv420p,");
			}
			f.append(p.flip ? "hflip," : "").append(new String[] {"", "transpose=1,", "hflip,vflip,", "transpose=2,"}[p.turns]);
			int x0 = clamp((int)Math.round(p.x*w), 0, w - 1), x1 = clamp((int)Math.round((p.x + p.w)*w), x0 + 1, w);
			int y0 = clamp((int)Math.round(p.y*h), 0, h - 1), y1 = clamp((int)Math.round((p.y + p.h)*h), y0 + 1, h);
			double cx = Math.max(0, -p.x/p.w), cy = Math.max(0, -p.y/p.h), cw = Math.min(1 - cx, (x1 - x0)/(p.w*w)), ch = Math.min(1 - cy, (y1 - y0)/(p.h*h));
			if (cw < 0.999 || ch < 0.999) {
				f.append("crop=w=iw*").append(num(cw)).append(":h=ih*").append(num(ch)).append(":x=iw*").append(num(cx)).append(":y=ih*").append(num(cy)).append(",");
			}
			f.append("scale=").append(x1 - x0).append(":").append(y1 - y0).append(EXACT).append(",setsar=1,");
			if (p.bright != 0 || p.contrast != 0 || p.color != 0) {
				f.append("eq=brightness=").append(num(p.bright/250.0)).append(":contrast=").append(num(1 + p.contrast/125.0)).append(":saturation=").append(num(1 + p.color/100.0)).append(",");
			}
			if (p.warm != 0) {
				f.append("colortemperature=temperature=").append(6500 - p.warm*(p.warm > 0 ? 35 : 60)).append(",");
			}
			if (p.sharp > 0) {
				f.append("unsharp=5:5:").append(num(p.sharp/50.0)).append(":5:5:0,");
			} else if (p.sharp < 0) {
				f.append("gblur=sigma=").append(num(-p.sharp*h/5000.0)).append(",");
			}
			f.append("scale=").append(EXACT.substring(1)).append(",format=bgr24");
			return x1 - x0 == w && y1 - y0 == h ? f.toString() : f + ",pad=" + w + ":" + h + ":" + x0 + ":" + y0 + ":color=black";
		}

		/** Scrive in out il prossimo fotogramma; se il file finisce prima, ripete l'ultimo. */
		void read(byte[] out) throws IOException {
			if (visible() && p.reversed) {
				readBack();
			} else if (in != null) {
				if (pull()) {
					seen = true;
				} else if (!seen) {
					last();
				}
			}
			System.arraycopy(held, 0, out, 0, size);
			double u = Math.min(1, (local + at/rate)*fps/p.frames), light = p.light0 + (p.light1 - p.light0)*u;
			if (light < 0.999) {
				blend(out, null, light);
			}
			if (mix != null) {
				mix.read(over);
				blend(out, over, 1 - (p.mix0 + (p.mix1 - p.mix0)*u));
			}
			at++;
		}

		private boolean pull() throws IOException {
			if (in.readNBytes(spare, 0, size) < size) {
				in.close();
				in = InputStream.nullInputStream();
				return false;
			}
			byte[] b = held;
			held = spare;
			spare = b;
			return true;
		}

		/** Oltre l'ultima immagine del file (il suono a volte dura di più): si recupera l'ultima buona. */
		private void last() throws IOException {
			seen = true;
			for (double early = 1; early < 200 && p.media.video >= 0 && !p.media.picture; early *= 6) {
				process.destroyForcibly();
				open(p.source(local*fps, fps), 0.5, early);
				boolean any = false;
				while (pull()) {
					any = true;
				}
				if (any) {
					return;
				}
			}
		}

		/** Al contrario: si leggono in avanti gruppi di fotogrammi e si restituiscono dall'ultimo al primo. */
		private void readBack() throws IOException {
			if (back.isEmpty()) {
				int left = (int)Math.round((p.frames/fps - local)*rate - at);
				int n = Math.max(1, Math.min(left, clamp((300<<20)/size, 6, 90)));
				if (process != null) {
					process.destroyForcibly();
				}
				open(Math.max(0, p.source((local + (at + n)/rate)*fps, fps)), n/rate*p.speed, 0);
				for (int i = 0; i < n; i++) {
					byte[] b = new byte[size];
					if (in.readNBytes(b, 0, size) < size) {
						break;
					}
					back.push(b);
				}
				while (!back.isEmpty() && back.size() < n) {
					back.push(back.peek());
				}
			}
			held = back.isEmpty() ? held : back.pop();
		}

		static void blend(byte[] a, byte[] b, double keep) {
			int k = (int)Math.round(Math.max(0, Math.min(1, keep))*256), parts = 16;
			IntStream.range(0, parts).parallel().forEach(n -> {
				for (int i = (int)((long)a.length*n/parts), e = (int)((long)a.length*(n + 1)/parts); i < e; i++) {
					a[i] = (byte)((a[i]&255)*k + (b == null ? 0 : (b[i]&255)*(256 - k))>>8);
				}
			});
		}

		@Override
		public void close() {
			if (process != null) {
				process.destroyForcibly();
			}
			if (mix != null) {
				mix.close();
			}
		}
	}

	/** I video HDR dei telefoni vanno riportati ai colori normali, se questa copia di FFmpeg sa farlo. */
	static final class Hdr {
		static final boolean READY = check();

		private static boolean check() {
			try {
				String all = Tool.run(Tool.need(), "-hide_banner", "-filters");
				return all.contains(" zscale ") && all.contains(" tonemap ");
			} catch (IOException e) {
				return false;
			}
		}
	}

	/** I fotogrammi finiti di un filmato, con scritte, immagini e dissolvenze: gli stessi per l'anteprima e per il salvataggio. */
	static final class MovieVideo implements Closeable {
		private final Movie m;
		private final int w, h;
		private final double rate, from;
		private final Map<Extra, Object> ready = new IdentityHashMap<>();
		private long at;
		private int index = -1, nextIndex = -1;
		private PieceVideo now, next;

		MovieVideo(Movie m, int w, int h, double rate, double from) {
			this.m = m;
			this.w = w;
			this.h = h;
			this.rate = rate;
			this.from = from;
		}

		private double frame(long n) {
			return from + n*m.fps/rate;
		}

		private static int whole(double frame) {
			return (int)Math.floor(frame + 1e-4);
		}

		private PieceVideo open(int i, long n) throws IOException {
			return new PieceVideo(m.pieces.get(i), w, h, m.fps, rate, Math.max(0, frame(n) - m.starts[i])/m.fps);
		}

		/** Disegna il prossimo fotogramma in out; falso quando il filmato è finito. */
		boolean read(BufferedImage out) throws IOException {
			double f = frame(at);
			if (whole(f) >= m.length) {
				return false;
			}
			int i = m.pieceAt(whole(f));
			if (i != index) {
				if (now != null) {
					now.close();
				}
				now = nextIndex == i ? next : open(i, at);
				next = nextIndex == i ? null : next;
				index = i;
			}
			// il pezzo seguente si apre in anticipo, così il passaggio non fa scatti
			if (i + 1 < m.starts.length && nextIndex != i + 1 && m.starts[i + 1] - f < 1.5*m.fps) {
				long n = at;
				while (whole(frame(n)) < m.starts[i + 1]) {
					n++;
				}
				if (whole(frame(n)) < m.starts[i + 1] + m.pieces.get(i + 1).frames) {
					next = open(i + 1, n);
					nextIndex = i + 1;
				}
			}
			now.read(bytes(out));
			boolean any = m.extras.stream().anyMatch(e -> e.kind != Kind.SOUND && f >= e.start - 1e-4 && f < e.end - 1e-4);
			if (any) {
				Graphics2D g = out.createGraphics();
				for (Extra e : m.extras) {
					if (e.kind != Kind.SOUND && f >= e.start - 1e-4 && f < e.end - 1e-4) {
						paint(g, out, e, f);
					}
				}
				g.dispose();
			}
			at++;
			return true;
		}

		private void paint(Graphics2D g, BufferedImage out, Extra e, double f) throws IOException {
			if (e.kind == Kind.VIDEO) {
				int bw = even(e.w*w), bh = even(e.h*h);
				double t = Math.max(0, (e.in + (f - e.start)/m.fps)*e.movie.fps);
				MovieVideo v = (MovieVideo)ready.get(e);
				if (v == null) {
					v = new MovieVideo(e.movie, bw, bh, rate, t);
					ready.put(e, v);
				}
				BufferedImage im = new BufferedImage(bw, bh, BufferedImage.TYPE_3BYTE_BGR);
				if (v.read(im)) {
					Art.draw(g, im, e, w, h, e.level(f, m.fps));
				}
			} else if (e.kind == Kind.BLUR) {
				Art.blur(g, out, e, w, h);
			} else {
				Object im = ready.get(e);
				if (im == null) {
					im = Art.picture(e, w, h);
					ready.put(e, im);
				}
				Art.draw(g, (BufferedImage)im, e, w, h, e.level(f, m.fps));
			}
		}

		static BufferedImage still(Movie m, int frame, int w, int h) throws IOException {
			BufferedImage im = new BufferedImage(w, h, BufferedImage.TYPE_3BYTE_BGR);
			try (MovieVideo v = new MovieVideo(m, w, h, m.fps, clamp(frame, 0, m.length - 1))) {
				v.read(im);
			}
			return im;
		}

		@Override
		public void close() {
			if (now != null) {
				now.close();
			}
			if (next != null) {
				next.close();
			}
			for (Object o : ready.values()) {
				if (o instanceof MovieVideo) {
					((MovieVideo)o).close();
				}
			}
		}
	}

	/** Disegno degli elementi aggiunti. */
	static final class Art {
		static BufferedImage picture(Extra e, int w, int h) throws IOException {
			if (e.kind == Kind.TEXT) {
				return text(e, h);
			}
			BufferedImage src = ImageIO.read(e.media.still());
			int bw = Math.max(1, (int)Math.round(e.w*w)), bh = Math.max(1, (int)Math.round(e.h*h));
			// a metà per volta: riducendo in un colpo solo i bordi verrebbero seghettati
			while (src.getWidth() >= 2*bw && src.getHeight() >= 2*bh) {
				src = resize(src, src.getWidth()/2, src.getHeight()/2);
			}
			return resize(src, bw, bh);
		}

		static BufferedImage resize(BufferedImage src, int w, int h) {
			BufferedImage out = new BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB);
			Graphics2D g = out.createGraphics();
			g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
			g.drawImage(src, 0, 0, w, h, null);
			g.dispose();
			return out;
		}

		/** La scritta su fondo trasparente; e.h è l'altezza del carattere rispetto al quadro. */
		static BufferedImage text(Extra e, int h) {
			float size = (float)Math.max(4, e.h*h);
			Font font = new Font(e.font, Font.BOLD, 1).deriveFont(size);
			java.awt.font.FontRenderContext frc = new java.awt.font.FontRenderContext(null, true, true);
			String[] lines = e.text.split("\\R");
			List<TextLayout> all = new ArrayList<>();
			double wide = 1;
			for (String s : lines) {
				TextLayout t = new TextLayout(s.isBlank() ? " " : s, font, frc);
				all.add(t);
				wide = Math.max(wide, t.getAdvance());
			}
			double step = size*1.22, pad = size*0.45;
			BufferedImage im = new BufferedImage((int)Math.ceil(wide + 2*pad), (int)Math.ceil(step*lines.length + pad), BufferedImage.TYPE_INT_ARGB);
			Graphics2D g = im.createGraphics();
			g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
			g.setRenderingHint(RenderingHints.KEY_STROKE_CONTROL, RenderingHints.VALUE_STROKE_PURE);
			if (e.style == 1) {
				g.setColor(new Color(0, 0, 0, 165));
				g.fill(new RoundRectangle2D.Double(0, 0, im.getWidth(), im.getHeight(), size*0.4, size*0.4));
			}
			for (int i = 0; i < lines.length; i++) {
				Shape s = all.get(i).getOutline(AffineTransform.getTranslateInstance((im.getWidth() - all.get(i).getAdvance())/2, pad/2 + step*i + size*0.95));
				if (e.style == 0) {
					g.setColor(new Color(0, 0, 0, 215));
					g.setStroke(new BasicStroke(size*0.14f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
					g.draw(s);
				}
				g.setColor(new Color(e.rgb));
				g.fill(s);
			}
			g.dispose();
			return im;
		}

		static void draw(Graphics2D g, BufferedImage im, Extra e, int w, int h, double level) {
			g.setComposite(AlphaComposite.SrcOver.derive((float)level));
			g.drawImage(im, (int)Math.round(e.x*w - im.getWidth()/2.0), (int)Math.round(e.y*h - im.getHeight()/2.0), null);
			g.setComposite(AlphaComposite.SrcOver);
		}

		/** Sfoca una zona riducendola a poche macchie e poi ingrandendole. */
		static void blur(Graphics2D g, BufferedImage out, Extra e, int w, int h) {
			Rectangle r = new Rectangle((int)Math.round((e.x - e.w/2)*w), (int)Math.round((e.y - e.h/2)*h), (int)Math.round(e.w*w), (int)Math.round(e.h*h)).intersection(new Rectangle(w, h));
			if (r.width < 2 || r.height < 2) {
				return;
			}
			double cell = Math.max(2, Math.min(r.width, r.height)/7.0);
			BufferedImage small = out.getSubimage(r.x, r.y, r.width, r.height);
			int sw = Math.max(2, (int)(r.width/cell)), sh = Math.max(2, (int)(r.height/cell));
			while (small.getWidth() >= 2*sw && small.getHeight() >= 2*sh) {
				small = resize(small, small.getWidth()/2, small.getHeight()/2);
			}
			small = resize(small, sw, sh);
			// il bordo si prolunga di una macchia, così la sfocatura arriva piena fino ai lati
			BufferedImage im = resize(small, r.width, r.height);
			g.drawImage(im, r.x, r.y, null);
		}
	}

	// ==================== Lettura dei suoni ====================

	static final int RATE = 48000;

	/** Il suono di un pezzo: stereo, 48000 campioni al secondo, alternando sinistro e destro. */
	static final class PieceAudio implements Closeable {
		private static final int GROUP = 120*RATE;
		private final Piece p;
		private final double fps;
		private final long total;
		private final PieceAudio mix;
		private long at, limit;
		private Process process;
		private InputStream in;
		private byte[] raw = new byte[0];
		private float[] over = new float[0];

		PieceAudio(Piece p, double fps, long skip) throws IOException {
			this.p = p;
			this.fps = fps;
			total = Math.max(1, Math.round(p.frames/fps*RATE));
			at = limit = skip;
			mix = p.mix == null ? null : new PieceAudio(p.mix, fps, skip);
			if (silent()) {
				limit = Long.MAX_VALUE;
			} else {
				open();
			}
		}

		private boolean silent() {
			return p.media == null || p.media.audio < 0 || p.gain0 == 0 && p.gain1 == 0;
		}

		/** Al contrario si procede a gruppi di due minuti: FFmpeg per girare il suono deve tenerlo tutto in memoria. */
		private void open() throws IOException {
			limit = p.reversed ? Math.min(total, at + GROUP) : total;
			double a = (double)at/RATE*fps, b = (double)limit/RATE*fps, secs = (limit - at)*p.speed/RATE;
			double from = Math.max(0, p.source(p.reversed ? b : a, fps)), start = Math.max(0, from - 0.1);
			StringBuilder f = new StringBuilder("aresample=" + RATE + ":async=1:first_pts=0,aformat=channel_layouts=stereo,atrim=start=" + num(from - start) + ":duration=" + num(secs) + ",asetpts=PTS-STARTPTS");
			f.append(p.clean ? ",afftdn=nr=20:nf=-35:tn=1" : "").append(p.reversed ? ",areverse" : "");
			if (p.speed != 1 && !p.keepPitch) {
				f.append(",asetrate=").append(Math.round(RATE*p.speed)).append(",aresample=").append(RATE);
			} else if (p.speed != 1) {
				double v = p.speed;
				for (; v < 0.5; v /= 0.5) {
					f.append(",atempo=0.5");
				}
				for (; v > 2; v /= 2) {
					f.append(",atempo=2");
				}
				f.append(",atempo=").append(num(v));
			}
			close(process);
			process = Tool.start(Arrays.asList(Tool.need(), "-nostdin", "-v", "quiet", "-ss", num(start), "-t", num(secs + 0.5), "-i", p.media.file.getPath(), "-map", "0:" + p.media.audio, "-vn", "-sn", "-af", f.toString(), "-ac", "2", "-f", "f32le", "-"), true);
			in = process.getInputStream();
		}

		/** Legge n campioni in out a partire da off; dove il file non ha suono mette silenzio. */
		void read(float[] out, int off, int n) throws IOException {
			Arrays.fill(out, 2*off, 2*(off + n), 0);
			for (int done = 0; done < n; ) {
				if (at >= limit) {
					open();
				}
				int k = (int)Math.min(n - done, limit - at);
				if (!silent()) {
					raw = raw.length < 8*k ? new byte[8*k] : raw;
					int got = in.readNBytes(raw, 0, 8*k)/4;
					ByteBuffer b = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN);
					for (int i = 0; i < got; i++) {
						double u = (double)(at + i/2)/total;
						out[2*(off + done) + i] = (float)(b.getFloat(4*i)*(p.gain0 + (p.gain1 - p.gain0)*Math.min(1, u)));
					}
				}
				at += k;
				done += k;
			}
			if (mix != null) {
				over = over.length < 2*n ? new float[2*n] : over;
				mix.read(over, 0, n);
				for (int i = 0; i < 2*n; i++) {
					double m = Math.PI/2*Math.min(1, p.mix0 + (p.mix1 - p.mix0)*(at - n + i/2)/total);
					out[2*off + i] = (float)(out[2*off + i]*Math.cos(m) + over[i]*Math.sin(m));
				}
			}
		}

		private static void close(Process p) {
			if (p != null) {
				p.destroyForcibly();
			}
		}

		@Override
		public void close() {
			close(process);
			if (mix != null) {
				mix.close();
			}
		}
	}

	/** Il suono finito di un filmato, con le musiche aggiunte. */
	static final class MovieAudio implements Closeable {
		private static final int SOFT = RATE/300;
		private final Movie m;
		private final Map<Extra, Closeable> open = new IdentityHashMap<>();
		private final Map<Extra, Long> loops = new IdentityHashMap<>();
		private long at;
		private int index = -1, nextIndex = -1;
		private PieceAudio now, next;
		private float[] over = new float[0];

		MovieAudio(Movie m, double fromFrame) {
			this.m = m;
			at = Math.round(fromFrame/m.fps*RATE);
		}

		private long sample(int frame) {
			return Math.round(frame/m.fps*RATE);
		}

		private long end(int piece) {
			return piece + 1 < m.starts.length ? sample(m.starts[piece + 1]) : sample(m.length);
		}

		/** Legge al massimo n campioni e dice quanti ne ha letti: 0 quando il filmato è finito. */
		int read(float[] out, int n) throws IOException {
			int size = (int)Math.max(0, Math.min(n, sample(m.length) - at));
			for (int done = 0; done < size; ) {
				int i = clamp(m.pieceAt((int)((at + done)*m.fps/RATE + 1e-6)), 0, m.starts.length - 1);
				i += at + done >= end(i) && i + 1 < m.starts.length ? 1 : 0;
				long s = sample(m.starts[i]);
				if (i != index) {
					if (now != null) {
						now.close();
					}
					now = nextIndex == i ? next : new PieceAudio(m.pieces.get(i), m.fps, Math.max(0, at + done - s));
					next = nextIndex == i ? null : next;
					index = i;
				}
				if (i + 1 < m.starts.length && nextIndex != i + 1 && end(i) - at < 1.5*RATE) {
					next = new PieceAudio(m.pieces.get(i + 1), m.fps, 0);
					nextIndex = i + 1;
				}
				int k = (int)Math.max(1, Math.min(size - done, end(i) - at - done));
				now.read(out, done, k);
				soften(out, done, k, i, at + done - s, end(i) - s);
				done += k;
			}
			for (Extra e : m.extras) {
				if (e.kind == Kind.SOUND || e.movie != null && e.volume > -80) {
					add(e, out, size);
				}
			}
			at += size;
			return size;
		}

		/** Toglie lo scatto che si sentirebbe dove due pezzi che non si seguono vengono accostati. */
		private void soften(float[] out, int off, int n, int i, long pos, long size) {
			boolean start = i > 0 && !Piece.follows(m.pieces.get(i - 1), m.pieces.get(i), m.fps) && m.pieces.get(i - 1).mix == null && m.pieces.get(i).mix == null;
			boolean end = i + 1 < m.starts.length && !Piece.follows(m.pieces.get(i), m.pieces.get(i + 1), m.fps) && m.pieces.get(i).mix == null && m.pieces.get(i + 1).mix == null;
			for (int k = 0; k < n && (start || end); k++) {
				double g = Math.min(start ? (double)(pos + k)/SOFT : 1, end ? (double)(size - 1 - pos - k)/SOFT : 1);
				if (g < 1) {
					out[2*(off + k)] *= (float)Math.max(0, g);
					out[2*(off + k) + 1] *= (float)Math.max(0, g);
				}
			}
		}

		private void add(Extra e, float[] out, int n) throws IOException {
			long s = sample(e.start), t = sample(e.end);
			int a = (int)Math.max(0, Math.min(n, s - at)), b = (int)Math.max(0, Math.min(n, t - at));
			if (a >= b) {
				return;
			}
			over = over.length < 2*n ? new float[2*n] : over;
			Arrays.fill(over, 0, 2*(b - a), 0);
			double secs = e.in + (double)(at + a - s)/RATE;
			if (e.kind == Kind.SOUND) {
				music(e, secs, b - a);
			} else {
				if (!open.containsKey(e)) {
					open.put(e, new MovieAudio(e.movie, secs*e.movie.fps));
				}
				((MovieAudio)open.get(e)).read(over, b - a);
			}
			double g = Math.pow(10, e.volume/20);
			for (int i = 0; i < b - a; i++) {
				double level = g*e.level((double)(at + a + i)/RATE*m.fps, m.fps);
				out[2*(a + i)] += (float)(over[2*i]*level);
				out[2*(a + i) + 1] += (float)(over[2*i + 1]*level);
			}
		}

		/** Un brano può ricominciare da capo: loops ricorda quanti campioni restano prima della fine. */
		private void music(Extra e, double secs, int n) throws IOException {
			for (int done = 0; done < n; ) {
				long left = loops.getOrDefault(e, 0L);
				if (left <= 0) {
					double from = secs + (double)done/RATE;
					if (from >= e.media.seconds - 0.01 && !e.loop) {
						return;
					}
					from %= e.media.seconds;
					left = Math.max(1, Math.round((e.media.seconds - from)*RATE));
					Closeable old = open.put(e, new PieceAudio(new Piece(e.media, from, (int)Math.ceil(left/480.0)), 100, 0));
					if (old != null) {
						old.close();
					}
				}
				int k = (int)Math.min(left, n - done);
				((PieceAudio)open.get(e)).read(over, done, k);
				loops.put(e, left - k);
				done += k;
			}
		}

		static float peak(Movie m) throws IOException {
			float top = 0;
			float[] buf = new float[2*RATE];
			try (MovieAudio a = new MovieAudio(m, 0)) {
				long done = 0, all = Math.round(m.seconds()*RATE);
				for (int n = a.read(buf, RATE); n > 0; n = a.read(buf, RATE)) {
					for (int i = 0; i < 2*n; i++) {
						top = Math.max(top, Math.abs(buf[i]));
					}
					done += n;
					Job.step((double)done/all);
				}
			}
			return top;
		}

		@Override
		public void close() throws IOException {
			for (Closeable c : Arrays.asList(now, next)) {
				if (c != null) {
					c.close();
				}
			}
			for (Closeable c : open.values()) {
				c.close();
			}
		}
	}

	// ==================== Formati ====================

	static final class Format {
		static final Format[] VIDEOS = {
			new Format("MP4 (H.264)", "mp4", "mp4", "libx264", "aac"), new Format("MP4 (H.265, più leggero)", "mp4", "mp4", "libx265", "aac"),
			new Format("MP4 (AV1, il più leggero)", "mp4", "mp4", "libsvtav1", "aac"), new Format("MKV (H.264)", "mkv", "matroska", "libx264", "aac"),
			new Format("WEBM (VP9, per il web)", "webm", "webm", "libvpx-vp9", "libopus"), new Format("MOV (ProRes, per il montaggio)", "mov", "mov", "prores_ks", "pcm_s16le"),
			new Format("AVI (MPEG-4)", "avi", "avi", "mpeg4", "libmp3lame"), new Format("WMV", "wmv", "asf", "wmv2", "wmav2"), new Format("GIF animata (senza audio)", "gif", "gif", "gif", null)
		};
		static final Format[] SOUNDS = {
			new Format("MP3", "mp3", "mp3", null, "libmp3lame"), new Format("M4A (AAC)", "m4a", "ipod", null, "aac"), new Format("WAV (non compresso)", "wav", "wav", null, "pcm_s16le"),
			new Format("FLAC (senza perdita)", "flac", "flac", null, "flac"), new Format("OGG (Vorbis)", "ogg", "ogg", null, "libvorbis"), new Format("OPUS", "opus", "opus", null, "libopus")
		};
		final String name, ext, muxer, video, audio;

		Format(String name, String ext, String muxer, String video, String audio) {
			this.name = name;
			this.ext = ext;
			this.muxer = muxer;
			this.video = video;
			this.audio = audio;
		}

		/** Vero se si può chiedere un file di una certa grandezza. */
		boolean sizable() {
			return !video.equals("gif") && !video.equals("prores_ks");
		}

		List<String> videoArgs(Options o, double seconds, boolean sound) {
			int q = Math.min(2, o.quality), kbps = 0;
			List<String> a = new ArrayList<>(Arrays.asList("-c:v", video));
			if (o.quality == 3 && sizable()) {
				kbps = (int)(o.megabytes*8000*0.94/seconds) - (sound ? audioRate(o) : 0);
				if (kbps < 60) {
					throw new IllegalArgumentException("In " + o.megabytes + " MB non ci sta un video di " + time(seconds) + ".\nScegli una dimensione più grande, oppure accorcia il video.");
				}
				a.addAll(Arrays.asList("-b:v", kbps + "k"));
				a.addAll(video.matches("libx26.") ? Arrays.asList("-maxrate", kbps*5/4 + "k", "-bufsize", kbps*2 + "k") : List.of());
			}
			boolean free = kbps == 0;
			switch (video) {
				case "libx264":
					a.addAll(Arrays.asList("-preset", "medium"));
					a.addAll(free ? Arrays.asList("-crf", "" + new int[] {17, 21, 27}[q]) : List.of());
					break;
				case "libx265":
					a.addAll(Arrays.asList("-preset", "medium", "-x265-params", "log-level=error"));
					a.addAll(ext.equals("mp4") ? Arrays.asList("-tag:v", "hvc1") : List.of());
					a.addAll(free ? Arrays.asList("-crf", "" + new int[] {20, 25, 31}[q]) : List.of());
					break;
				case "libsvtav1":
					a.addAll(Arrays.asList("-preset", "7"));
					a.addAll(free ? Arrays.asList("-crf", "" + new int[] {24, 32, 42}[q]) : List.of());
					break;
				case "libvpx-vp9":
					a.addAll(Arrays.asList("-row-mt", "1", "-deadline", "good", "-cpu-used", "4"));
					a.addAll(free ? Arrays.asList("-crf", "" + new int[] {23, 31, 39}[q], "-b:v", "0") : List.of());
					break;
				case "prores_ks":
					a.addAll(Arrays.asList("-profile:v", "" + (3 - q), "-vendor", "apl0"));
					break;
				case "gif":
					return List.of("-c:v", "gif");
				default:
					a.addAll(free ? Arrays.asList("-q:v", "" + new int[] {2, 4, 8}[q]) : List.of());
			}
			return a;
		}

		int audioRate(Options o) {
			return o.quality == 3 ? Math.min(128, Math.max(48, (int)(o.megabytes*8000/Math.max(1, o.seconds)/8))) : new int[] {256, 192, 128}[Math.min(2, o.quality)];
		}

		List<String> audioArgs(Options o) {
			return audio.equals("flac") || audio.startsWith("pcm") ? Arrays.asList("-c:a", audio) : Arrays.asList("-c:a", audio, "-b:a", audioRate(o) + "k");
		}

		String pixels() {
			return video.equals("prores_ks") ? "yuv422p10le" : "yuv420p";
		}

		@Override
		public String toString() {
			return name;
		}
	}

	/** Scelte di salvataggio; side (lato corto) e fps a 0 significano "come l'originale"; quality 3 = grandezza scelta. */
	static final class Options {
		Format format = Format.VIDEOS[0];
		int quality = 1, megabytes = 25, side = 0;
		double fps = 0, seconds;
	}

	// ==================== Salvataggio ====================

	static final class Export {

		/** Salva passando da un file temporaneo, così un errore non rovina mai un file già esistente. */
		static void save(Movie m, File target, Options o, File tags) throws Exception {
			String ffmpeg = Tool.need();
			for (Media s : m.sources()) {
				if (!s.file.isFile()) {
					throw new IOException("Manca un file usato da questo video:\n" + s.file);
				}
			}
			File folder = target.getAbsoluteFile().getParentFile(), raw = null, temp = File.createTempFile("video", "." + o.format.ext, folder);
			o.seconds = m.seconds();
			String title = Job.note;
			try {
				boolean sound = o.format.audio != null && m.hasSound();
				float[] top = {0};
				if (sound) {
					raw = File.createTempFile("suono", ".raw");
					Job.note = title + " (preparo l'audio)";
					top[0] = audio(m, raw, o.format.video == null ? 0.6 : 0.08);
				} else if (o.format.video == null) {
					throw new IOException("Questo video non ha audio.");
				}
				Job.note = title;
				List<String> cmd = new ArrayList<>(Arrays.asList(ffmpeg, "-y", "-nostdin", "-v", "error"));
				int inputs = 0;
				boolean gif = "gif".equals(o.format.video);
				int side = o.side > 0 ? o.side : gif ? Math.min(360, Math.min(m.w, m.h)) : Math.min(m.w, m.h);
				int w = even((double)m.w*side/Math.min(m.w, m.h)), h = even((double)m.h*side/Math.min(m.w, m.h));
				double fps = o.fps > 0 ? o.fps : gif ? Math.min(15, m.fps) : m.fps;
				if (o.format.video != null) {
					cmd.addAll(Arrays.asList("-f", "rawvideo", "-pix_fmt", "bgr24", "-s", w + "x" + h, "-r", rate(fps), "-i", "pipe:0"));
					inputs++;
				}
				if (sound) {
					cmd.addAll(Arrays.asList("-f", "f32le", "-ar", "" + RATE, "-ac", "2", "-i", raw.getPath()));
					inputs++;
				}
				if (tags != null && tags.isFile() && !gif) {
					cmd.addAll(Arrays.asList("-i", tags.getPath(), "-map_metadata", "" + inputs, "-map_chapters", "-1"));
				}
				if (o.format.video != null) {
					cmd.addAll(Arrays.asList("-map", "0:v", "-vf", gif ? "split[a][b];[a]palettegen=stats_mode=single[p];[b][p]paletteuse=new=1:dither=bayer:bayer_scale=4" : "scale=out_color_matrix=bt709:out_range=tv" + PieceVideo.EXACT + ",format=" + o.format.pixels()));
					cmd.addAll(gif ? List.of() : Arrays.asList("-colorspace", "bt709", "-color_primaries", "bt709", "-color_trc", "bt709", "-color_range", "tv"));
					cmd.addAll(o.format.videoArgs(o, o.seconds, sound));
				}
				if (sound) {
					cmd.addAll(Arrays.asList("-map", inputs - 1 + ":a"));
					// se la somma dei suoni supera il massimo, si abbassa tutto quanto basta
					cmd.addAll(top[0] > 1 ? Arrays.asList("-af", "volume=" + num(0.98/top[0])) : List.of());
					cmd.addAll(o.format.audioArgs(o));
				}
				cmd.addAll(o.format.ext.matches("mp4|mov|m4a") ? Arrays.asList("-movflags", "+faststart") : List.of());
				cmd.addAll(Arrays.asList("-f", o.format.muxer, temp.getPath()));
				encode(cmd, m, w, h, fps, o.format, title);
				Files.move(temp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING);
			} finally {
				temp.delete();
				if (raw != null) {
					raw.delete();
				}
			}
		}

		/** Prepara il suono in un file di appoggio e restituisce il volume più alto. */
		private static float audio(Movie m, File raw, double share) throws IOException {
			float top = 0;
			float[] buf = new float[2*RATE];
			ByteBuffer b = ByteBuffer.allocate(8*RATE).order(ByteOrder.LITTLE_ENDIAN);
			try (MovieAudio a = new MovieAudio(m, 0); OutputStream out = new FileOutputStream(raw)) {
				long done = 0;
				for (int n = a.read(buf, RATE); n > 0; n = a.read(buf, RATE)) {
					b.clear();
					for (int i = 0; i < 2*n; i++) {
						top = Math.max(top, Math.abs(buf[i]));
						b.putFloat(buf[i]);
					}
					out.write(b.array(), 0, b.position());
					done += n;
					Job.step(share*Math.min(1, done/(m.seconds()*RATE)));
				}
			}
			return top;
		}

		private static void encode(List<String> cmd, Movie m, int w, int h, double fps, Format format, String title) throws Exception {
			Process p = Tool.start(cmd, false);
			StringBuffer errors = new StringBuffer();
			Thread out = Tool.drain(p.getInputStream(), new StringBuffer()), err = Tool.drain(p.getErrorStream(), errors);
			boolean broken = false;
			try {
				if (format.video == null) {
					p.getOutputStream().close();
				} else {
					broken = !send(p.getOutputStream(), m, w, h, fps, title);
				}
				while (!p.waitFor(200, TimeUnit.MILLISECONDS)) {
					Job.check();
				}
				out.join();
				err.join();
				Job.check();
				if (p.exitValue() != 0 || broken) {
					throw new IOException("FFmpeg non è riuscito a creare il file " + format.name + ".\n" + Tool.shorten(errors));
				}
			} finally {
				p.destroyForcibly();
			}
		}

		/** Prepara i fotogrammi in un filo separato mentre FFmpeg comprime i precedenti; falso se FFmpeg si è fermato. */
		private static boolean send(OutputStream pipe, Movie m, int w, int h, double fps, String title) throws Exception {
			long all = Math.max(1, Math.round(m.seconds()*fps)), begin = System.nanoTime();
			BlockingQueue<BufferedImage> free = new ArrayBlockingQueue<>(4), full = new ArrayBlockingQueue<>(5);
			for (int i = 0; i < 4; i++) {
				free.add(new BufferedImage(w, h, BufferedImage.TYPE_3BYTE_BGR));
			}
			BufferedImage end = new BufferedImage(1, 1, BufferedImage.TYPE_3BYTE_BGR);
			Throwable[] failure = new Throwable[1];
			Thread reader = daemon("frames", () -> {
				try (MovieVideo v = new MovieVideo(m, w, h, fps, 0)) {
					for (BufferedImage im = free.take(); v.read(im); im = free.take()) {
						full.put(im);
					}
				} catch (InterruptedException e) {
					return;
				} catch (Throwable e) {
					failure[0] = e;
				}
				full.offer(end);
			});
			try (OutputStream o = pipe) {
				long n = 0;
				for (BufferedImage im = full.take(); im != end; im = full.take()) {
					o.write(bytes(im));
					free.add(im);
					n++;
					double part = Math.min(1, (double)n/all), secs = (System.nanoTime() - begin)/1e9;
					Job.step(0.08 + 0.92*part);
					if (secs > 4 && n%10 == 0) {
						Job.note = title + "   mancano circa " + time(secs/part*(1 - part)).replaceAll("\\.\\d+$", "");
					}
				}
			} catch (IOException e) {
				return false;
			} finally {
				reader.interrupt();
				reader.join(3000);
			}
			if (failure[0] != null) {
				throw failure[0] instanceof Exception ? (Exception)failure[0] : new ExecutionException(failure[0]);
			}
			return true;
		}

		/** Copia i dati così come sono: immediato e senza perdita, ma si può cominciare solo da un fotogramma chiave. */
		static void copy(Piece p, double fps, File target) throws Exception {
			File temp = File.createTempFile("video", target.getName().replaceFirst("^.*\\.", "."), target.getAbsoluteFile().getParentFile());
			try {
				Job.step(-1);
				Process run = Tool.start(Arrays.asList(Tool.need(), "-y", "-nostdin", "-v", "error", "-ss", num(p.in), "-i", p.media.file.getPath(), "-t", num(p.frames/fps), "-map", "0:v?", "-map", "0:a?", "-c", "copy",
					"-avoid_negative_ts", "make_zero", "-movflags", "+faststart", temp.getPath()), false);
				StringBuffer errors = new StringBuffer();
				Thread err = Tool.drain(run.getErrorStream(), errors);
				try {
					while (!run.waitFor(100, TimeUnit.MILLISECONDS)) {
						Job.check();
					}
					err.join();
				} finally {
					run.destroyForcibly();
				}
				if (run.exitValue() != 0) {
					throw new IOException("Con questo formato non si può copiare senza ricodificare.\nProva a salvare in .mkv, oppure usa \"Salva con nome\".\n" + Tool.shorten(errors));
				}
				Files.move(temp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING);
			} finally {
				temp.delete();
			}
		}
	}

	// ==================== Riproduzione ====================

	/** Mostra il filmato mentre lo prepara. Il tempo lo dà la scheda audio, così immagini e suoni restano insieme. */
	static final class Player {
		private volatile Object session;
		private Thread thread;
		volatile boolean loop;
		volatile int position;

		private static final class Shot {
			final BufferedImage image;
			final double time;

			Shot(BufferedImage image, double time) {
				this.image = image;
				this.time = time;
			}
		}

		boolean isPlaying() {
			return session != null;
		}

		/** Mostra da "from" a "end"; se la ripetizione è attiva riparte da "loopStart". */
		void play(Movie m, int from, int loopStart, int end, int w, int h, Consumer<BufferedImage> screen, Runnable onEnd) {
			stop();
			Object mine = new Object();
			session = mine;
			position = from;
			thread = daemon("player", () -> {
				try {
					int start = from;
					Movie part = m.slice(0, end);
					do {
						run(mine, part, start, w, h, screen);
						start = loopStart;
					} while (session == mine && loop && end > loopStart);
				} catch (Exception e) {
					// un file illeggibile interrompe solo la riproduzione
				}
				if (session == mine) {
					session = null;
					SwingUtilities.invokeLater(onEnd);
				}
			});
		}

		private void run(Object mine, Movie m, int from, int w, int h, Consumer<BufferedImage> screen) throws Exception {
			double rate = m.fps > 31 ? m.fps/Math.ceil(m.fps/30.5) : m.fps;
			BlockingQueue<Shot> shots = new ArrayBlockingQueue<>(10);
			double[] jump = {-1};
			boolean[] stop = {false, false};
			Thread feeder = daemon("feeder", () -> {
				MovieVideo v = new MovieVideo(m, w, h, rate, from);
				try {
					double base = 0;
					for (long n = 0; !stop[0]; n++) {
						double to;
						synchronized (jump) {
							to = jump[0];
							jump[0] = -1;
						}
						if (to >= 0) {
							// il computer non riesce a tenere il passo: si salta avanti
							v.close();
							v = new MovieVideo(m, w, h, rate, from + to*m.fps);
							base = to;
							n = 0;
						}
						BufferedImage im = new BufferedImage(w, h, BufferedImage.TYPE_3BYTE_BGR);
						if (!v.read(im)) {
							break;
						}
						shots.put(new Shot(im, base + n/rate));
					}
				} catch (IOException | InterruptedException e) {
					// riproduzione fermata
				} finally {
					v.close();
					stop[1] = true;
				}
			});
			SourceDataLine line = line();
			Thread sound = null;
			try (MovieAudio audio = new MovieAudio(m, from)) {
				for (int i = 0; i < 500 && shots.isEmpty() && !stop[1] && session == mine; i++) {
					Thread.sleep(10);
				}
				if (line != null) {
					line.start();
					sound = daemon("sound", () -> talk(audio, line, stop));
				}
				long begin = System.nanoTime(), still = begin, last = -1;
				Shot shot = null;
				while (session == mine) {
					long played = line == null ? 0 : line.getLongFramePosition();
					if (played != last) {
						last = played;
						still = System.nanoTime();
					}
					double now = line == null ? (System.nanoTime() - begin)/1e9 : (double)played/RATE;
					position = Math.min(m.length, (int)(from + now*m.fps));
					shot = shot == null ? shots.poll() : shot;
					boolean over = shot == null && stop[1] && shots.isEmpty();
					if (over && now >= (m.length - from)/m.fps - 0.02 || System.nanoTime() - still > 1500000000L && line != null && (over || !sound.isAlive())) {
						break;
					}
					if (shot != null && shot.time <= now + 0.004) {
						if (now - shot.time > 1 && shots.isEmpty()) {
							synchronized (jump) {
								jump[0] = jump[0] < 0 ? now + 0.6 : jump[0];
							}
						}
						if (now - shot.time < 0.12 || shots.isEmpty()) {
							screen.accept(shot.image);
						}
						shot = null;
					} else {
						Thread.sleep(4);
					}
				}
			} finally {
				stop[0] = true;
				feeder.interrupt();
				if (line != null) {
					line.stop();
					line.flush();
					line.close();
				}
				if (sound != null) {
					sound.join(1000);
				}
			}
		}

		private static SourceDataLine line() {
			try {
				AudioFormat f = new AudioFormat(RATE, 16, 2, true, false);
				SourceDataLine line = AudioSystem.getSourceDataLine(f);
				line.open(f, RATE/8*4);
				return line;
			} catch (LineUnavailableException | IllegalArgumentException | SecurityException e) {
				return null;
			}
		}

		private static void talk(MovieAudio audio, SourceDataLine line, boolean[] stop) {
			float[] buf = new float[2048];
			byte[] raw = new byte[4096];
			try {
				for (int n = audio.read(buf, 1024); n > 0 && !stop[0]; n = audio.read(buf, 1024)) {
					for (int i = 0; i < 2*n; i++) {
						int v = Math.round(Math.max(-1, Math.min(1, buf[i]))*32767);
						raw[2*i] = (byte)v;
						raw[2*i + 1] = (byte)(v>>8);
					}
					line.write(raw, 0, 4*n);
				}
				if (!stop[0]) {
					line.drain();
				}
			} catch (IOException e) {
				// senza audio la riproduzione si ferma da sola
			}
		}

		void stop() {
			Thread t = thread;
			session = null;
			if (t != null) {
				try {
					t.join(1500);
				} catch (InterruptedException e) {
					Thread.currentThread().interrupt();
				}
				thread = null;
			}
		}
	}

	/** Prepara un fotogramma fermo alla volta, saltando le richieste già superate. */
	static final class Stills {
		private final BlockingDeque<Callable<BufferedImage>> wanted = new LinkedBlockingDeque<>();
		private final Consumer<BufferedImage> screen;

		Stills(Consumer<BufferedImage> screen) {
			this.screen = screen;
		}

		private volatile Thread thread;

		synchronized void ask(Movie m, int frame, int w, int h) {
			if (thread == null) {
				thread = daemon("stills", this::work);
			}
			wanted.clear();
			wanted.add(() -> MovieVideo.still(m, frame, w, h));
		}

		synchronized void forget() {
			wanted.clear();
			wanted.add(() -> null);
		}

		private void work() {
			while (true) {
				try {
					BufferedImage im = wanted.take().call();
					SwingUtilities.invokeLater(() -> {
						if (im != null && wanted.isEmpty()) {
							screen.accept(im);
						}
					});
				} catch (InterruptedException e) {
					return;
				} catch (Exception e) {
					// fotogramma illeggibile: resta quello di prima
				}
			}
		}
	}

	// ==================== Un video aperto, con la sua cronologia ====================

	static final class State {
		final Movie movie;
		final int start, end;

		State(Movie movie, int start, int end) {
			this.movie = movie;
			this.start = start;
			this.end = end;
		}
	}

	static final class Clip {
		String name;
		File source;
		Movie movie;
		int start, end;
		double viewStart, perPixel;
		boolean dirty;
		final Deque<State> undo = new ArrayDeque<>(), redo = new ArrayDeque<>();

		Clip(String name, File source, Movie movie, boolean dirty) {
			this.name = name;
			this.source = source;
			this.movie = movie;
			this.dirty = dirty;
		}

		boolean hasSelection() {
			return end > start;
		}

		int from() {
			return hasSelection() ? start : 0;
		}

		int to() {
			return hasSelection() ? end : movie.length;
		}

		void restore(Deque<State> source, Deque<State> other) {
			if (!source.isEmpty()) {
				other.push(new State(movie, start, end));
				State s = source.pop();
				movie = s.movie;
				start = s.start;
				end = s.end;
				dirty = true;
			}
		}

		boolean uses(File f) {
			return Stream.concat(Stream.of(movie), Stream.concat(undo.stream(), redo.stream()).map(s -> s.movie)).anyMatch(m -> m.sources().stream().anyMatch(s -> s.file.getAbsoluteFile().equals(f.getAbsoluteFile())));
		}

		@Override
		public String toString() {
			return (dirty ? "* " : "") + name;
		}
	}

	// ==================== Schermo ====================

	static final Color BACK = new Color(0x0F171E), LANE = new Color(0x141F28), PANEL = new Color(0x18242E), CARD = new Color(0x1E2C38), RAISED = new Color(0x2A3C4B),
		BORDER = new Color(0x34495A), GRID = new Color(0x233441), EDGE = new Color(0xFFB454), ACCENT = new Color(0x5BD0BC), TEXT = new Color(0xE4EDF3), MUTED = new Color(0x94A9B8),
		HEAD = new Color(0xFF6B5E), FAINT = new Color(0x5E7282);

	/** Il fotogramma in uso, oppure il benvenuto se non c'è nessun video aperto. */
	final class ScreenPanel extends JPanel {
		private static final long serialVersionUID = 2958103746501928374L;
		private volatile BufferedImage image;

		ScreenPanel() {
			setBackground(BACK);
			setPreferredSize(new Dimension(640, 360));
			setMinimumSize(new Dimension(240, 120));
			addMouseListener(new MouseAdapter() {
				@Override
				public void mouseClicked(MouseEvent e) {
					requestFocusInWindow();
					togglePlay();
				}
			});
			addComponentListener(new ComponentAdapter() {
				@Override
				public void componentResized(ComponentEvent e) {
					showStill();
				}
			});
		}

		void show(BufferedImage im) {
			image = im;
			repaint();
		}

		/** La misura del fotogramma da chiedere, in punti veri dello schermo anche quando Windows ingrandisce tutto. */
		Dimension size(Movie m) {
			GraphicsConfiguration gc = getGraphicsConfiguration();
			double zoom = gc == null ? 1 : gc.getDefaultTransform().getScaleX();
			double k = Math.min(1, Math.min(1600.0/m.w, Math.min((getWidth() - 16)*zoom/m.w, (getHeight() - 16)*zoom/m.h)));
			return new Dimension(even(Math.max(32, m.w*k)), even(Math.max(32, m.h*k)));
		}

		@Override
		protected void paintComponent(Graphics g0) {
			super.paintComponent(g0);
			Graphics2D g = (Graphics2D)g0;
			g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
			g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
			int w = getWidth(), h = getHeight();
			if (clip == null) {
				paintWelcome(g, w, h);
				return;
			}
			BufferedImage im = image;
			double k = Math.min((w - 16.0)/clip.movie.w, (h - 16.0)/clip.movie.h);
			int iw = (int)Math.round(clip.movie.w*k), ih = (int)Math.round(clip.movie.h*k), x = (w - iw)/2, y = (h - ih)/2;
			g.setColor(Color.BLACK);
			g.fillRect(x, y, iw, ih);
			if (im != null) {
				g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
				g.drawImage(im, x, y, iw, ih, null);
			}
			g.setColor(GRID);
			g.drawRect(x - 1, y - 1, iw + 1, ih + 1);
		}

		private void paintWelcome(Graphics2D g, int w, int h) {
			int top = h/2 - 66;
			g.setColor(CARD);
			g.fillRoundRect(w/2 - 84, top - 48, 168, 96, 14, 14);
			g.setColor(BORDER);
			for (int i = 0; i < 9; i++) {
				g.fillRoundRect(w/2 - 75 + i*17, top - 41, 10, 8, 4, 4);
				g.fillRoundRect(w/2 - 75 + i*17, top + 33, 10, 8, 4, 4);
			}
			g.setColor(ACCENT);
			g.fillRoundRect(w/2 - 75, top - 25, 46, 50, 6, 6);
			g.fillRoundRect(w/2 + 29, top - 25, 46, 50, 6, 6);
			g.setColor(EDGE);
			g.fillRoundRect(w/2 - 23, top - 25, 46, 50, 6, 6);
			g.setColor(CARD);
			g.fillPolygon(new int[] {w/2 - 8, w/2 + 12, w/2 - 8}, new int[] {top - 12, top, top + 12}, 3);
			g.setColor(TEXT);
			g.setFont(getFont().deriveFont(Font.BOLD, 18f));
			center(g, "Trascina qui i tuoi video", w, h/2 + 26);
			g.setColor(MUTED);
			g.setFont(getFont().deriveFont(13f));
			center(g, "oppure premi Apri. Se è la prima volta, premi F1 per la guida.", w, h/2 + 52);
			center(g, "MP4  MKV  MOV  AVI  WEBM  WMV  MPG  TS  FLV  3GP  GIF  e anche le foto", w, h/2 + 76);
		}

		private void center(Graphics2D g, String s, int w, int y) {
			g.drawString(s, (w - g.getFontMetrics().stringWidth(s))/2, y);
		}
	}

	// ==================== Striscia del tempo ====================

	final class TimePanel extends JPanel {
		private static final long serialVersionUID = 7710293846510293847L;
		static final int RULER = 24, FILM = 58, ROW = 18, ROWS = 3;
		private int anchor = -1;

		TimePanel() {
			setBackground(BACK);
			setPreferredSize(new Dimension(700, 178));
			setMinimumSize(new Dimension(300, 140));
			MouseAdapter mouse = new MouseAdapter() {
				@Override
				public void mousePressed(MouseEvent e) {
					if (clip == null) {
						return;
					}
					requestFocusInWindow();
					Extra hit = extraAt(e.getX(), e.getY());
					if (hit != null) {
						extraMenu(hit).show(TimePanel.this, e.getX(), e.getY());
						return;
					}
					if (!SwingUtilities.isLeftMouseButton(e)) {
						return;
					}
					int s = frameAt(e.getX());
					boolean sel = clip.hasSelection();
					if (sel && Math.abs(e.getX() - xOf(clip.start)) <= 5) {
						anchor = clip.end;
					} else if (sel && Math.abs(e.getX() - xOf(clip.end)) <= 5) {
						anchor = clip.start;
					} else if (e.isShiftDown()) {
						anchor = sel && s < clip.start ? clip.end : clip.start;
						select(Math.min(anchor, s), Math.max(anchor, s), s);
					} else {
						anchor = s;
						select(s, s, s);
					}
				}

				@Override
				public void mouseDragged(MouseEvent e) {
					if (clip != null && anchor >= 0) {
						scrollView(e.getX() < 0 ? e.getX() : Math.max(0, e.getX() - getWidth()));
						int s = frameAt(e.getX());
						select(Math.min(anchor, s), Math.max(anchor, s), s > anchor ? s - 1 : s);
					}
				}

				@Override
				public void mouseReleased(MouseEvent e) {
					anchor = -1;
				}

				@Override
				public void mouseClicked(MouseEvent e) {
					if (clip != null && e.getClickCount() == 2 && extraAt(e.getX(), e.getY()) == null) {
						select(0, clip.movie.length, frameAt(e.getX()));
					}
				}

				@Override
				public void mouseMoved(MouseEvent e) {
					boolean edge = clip != null && clip.hasSelection() && (Math.abs(e.getX() - xOf(clip.start)) <= 5 || Math.abs(e.getX() - xOf(clip.end)) <= 5);
					boolean over = clip != null && extraAt(e.getX(), e.getY()) != null;
					setCursor(Cursor.getPredefinedCursor(over ? Cursor.HAND_CURSOR : edge ? Cursor.E_RESIZE_CURSOR : Cursor.TEXT_CURSOR));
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

		int xOf(double frame) {
			return (int)Math.round((frame - clip.viewStart)/clip.perPixel);
		}

		int frameAt(int x) {
			return (int)Math.max(0, Math.min(clip.movie.length, Math.round(clip.viewStart + x*clip.perPixel)));
		}

		void zoom(double factor, int x) {
			double at = clip.viewStart + x*clip.perPixel;
			clip.perPixel *= factor;
			fixScale();
			clip.viewStart = at - x*clip.perPixel;
			fixView();
		}

		private void fixScale() {
			double all = clip.movie.length/(double)Math.max(1, getWidth());
			clip.perPixel = clip.perPixel <= 0 ? all : Math.min(all, Math.max(Math.min(all, 0.03), clip.perPixel));
		}

		void scrollView(int pixels) {
			clip.viewStart += pixels*clip.perPixel;
			fixView();
		}

		void fixView() {
			if (clip != null) {
				fixScale();
				double visible = getWidth()*clip.perPixel;
				clip.viewStart = Math.max(0, Math.min(clip.movie.length - visible, clip.viewStart));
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

		void follow(int frame) {
			int x = xOf(frame);
			if (x < 0 || x > getWidth()) {
				clip.viewStart = frame - getWidth()*clip.perPixel*0.05;
				fixView();
			}
		}

		/** Su quale riga disegnare ogni elemento, senza sovrapporli finché c'è posto. */
		private int[] rows() {
			List<Extra> all = clip.movie.extras;
			int[] rows = new int[all.size()], busy = new int[ROWS];
			Integer[] order = IntStream.range(0, rows.length).boxed().sorted(Comparator.comparingInt(i -> all.get(i).start)).toArray(Integer[]::new);
			for (int i : order) {
				int r = 0;
				while (r < ROWS - 1 && busy[r] > all.get(i).start) {
					r++;
				}
				rows[i] = r;
				busy[r] = Math.max(busy[r], all.get(i).end);
			}
			return rows;
		}

		private Extra extraAt(int x, int y) {
			int[] rows = rows();
			for (int i = rows.length - 1; i >= 0; i--) {
				Extra e = clip.movie.extras.get(i);
				int top = RULER + FILM + 4 + rows[i]*ROW;
				if (y >= top && y < top + ROW - 2 && x >= xOf(e.start) && x <= Math.max(xOf(e.start) + 6, xOf(e.end))) {
					return e;
				}
			}
			return null;
		}

		@Override
		protected void paintComponent(Graphics g0) {
			super.paintComponent(g0);
			Graphics2D g = (Graphics2D)g0;
			g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
			int w = getWidth(), h = getHeight();
			g.setColor(LANE);
			g.fillRect(0, RULER, w, FILM);
			if (clip == null) {
				g.fillRect(0, RULER + FILM + 3, w, h - RULER - FILM - 3);
				return;
			}
			int[] rows = rows();
			int used = Arrays.stream(rows).max().orElse(-1) + 1, top = RULER + FILM + 4 + used*ROW, x0 = xOf(clip.start), x1 = xOf(clip.end);
			g.fillRect(0, top, w, h - top);
			paintRuler(g, w, h);
			paintFilm(g, w);
			paintSound(g, w, top + (h - top)/2, (h - top)/2 - 3, x0, x1);
			for (int i = 0; i < rows.length; i++) {
				paintExtra(g, clip.movie.extras.get(i), RULER + FILM + 4 + rows[i]*ROW, w);
			}
			if (clip.hasSelection()) {
				g.setColor(new Color(255, 180, 84, 42));
				g.fillRect(x0, RULER, Math.max(1, x1 - x0), h - RULER);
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

		private void paintFilm(Graphics2D g, int w) {
			Movie m = clip.movie;
			Shape all = g.getClip();
			for (int i = Math.max(0, m.pieceAt(Math.max(0, (int)clip.viewStart))); i < m.starts.length; i++) {
				Piece p = m.pieces.get(i);
				int a = xOf(m.starts[i]), b = xOf(m.starts[i] + (double)p.frames);
				if (a > w) {
					break;
				}
				if (p.media != null && p.media.video >= 0) {
					double own = p.turns%2 == 0 ? (double)p.media.w/p.media.h : (double)p.media.h/p.media.w;
					int tile = Math.max(12, (int)(FILM*own));
					g.clipRect(a, RULER, b - a, FILM);
					for (int x = a + Math.max(0, -a/tile)*tile; x < Math.min(b, w); x += tile) {
						double f = Math.min(p.frames - 1, (x - a + tile/2.0)*clip.perPixel);
						BufferedImage im = p.media.thumb(p.source(f, m.fps), tile*clip.perPixel/m.fps*p.speed, this::repaint);
						if (im != null) {
							paintThumb(g, im, p, x, tile);
						}
					}
					g.setClip(all);
				}
				if (p.mix != null) {
					g.setColor(new Color(91, 208, 188, 110));
					g.fillPolygon(new int[] {a, b, b}, new int[] {RULER + FILM, RULER, RULER + FILM}, 3);
				}
				if (p.light0 != p.light1) {
					int left = (int)(FILM*(1 - p.light0)), right = (int)(FILM*(1 - p.light1));
					g.setColor(new Color(0, 0, 0, 150));
					g.fillPolygon(new int[] {a, b, b, a}, new int[] {RULER, RULER, RULER + right, RULER + left}, 4);
				}
				g.setColor(BACK);
				g.fillRect(a - (i > 0 ? 1 : 0), RULER, i > 0 ? 2 : 0, FILM);
			}
		}

		private void paintThumb(Graphics2D g0, BufferedImage im, Piece p, int x, int tile) {
			Graphics2D g = (Graphics2D)g0.create();
			g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
			g.translate(x + tile/2.0, RULER + FILM/2.0);
			g.rotate(Math.PI/2*p.turns);
			g.scale(p.flip ? -1 : 1, 1);
			int tw = p.turns%2 == 0 ? tile : FILM, th = p.turns%2 == 0 ? FILM : tile;
			g.drawImage(im, -tw/2, -th/2, tw, th, null);
			g.dispose();
		}

		private void paintSound(Graphics2D g, int w, int mid, int amp, int x0, int x1) {
			Movie m = clip.movie;
			g.setColor(GRID);
			g.drawLine(0, mid, w, mid);
			int i = Math.max(0, m.pieceAt(Math.max(0, (int)clip.viewStart)));
			for (int x = 0; x < w; x++) {
				double f = clip.viewStart + x*clip.perPixel;
				while (i + 1 < m.starts.length && m.starts[i + 1] <= f) {
					i++;
				}
				Piece p = m.pieces.get(i);
				if (f >= m.length) {
					break;
				}
				if (p.media != null && p.media.audio >= 0) {
					double a = p.source(f - m.starts[i], m.fps), b = p.source(f + clip.perPixel - m.starts[i], m.fps), u = (f - m.starts[i])/p.frames;
					int tall = (int)Math.round(amp*Math.min(1, p.media.loud(Math.min(a, b), Math.max(a, b))*(p.gain0 + (p.gain1 - p.gain0)*u)));
					g.setColor(x >= x0 && x < x1 ? EDGE : ACCENT);
					g.drawLine(x, mid - tall, x, mid + tall);
				}
			}
		}

		private void paintExtra(Graphics2D g, Extra e, int y, int w) {
			int a = Math.max(-10, xOf(e.start)), b = Math.min(w + 10, Math.max(xOf(e.end), xOf(e.start) + 6));
			if (b <= a) {
				return;
			}
			g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
			g.setColor(e.kind.tint);
			g.fillRoundRect(a, y, b - a - 1, ROW - 2, 7, 7);
			Shape all = g.getClip();
			g.clipRect(a, y, b - a - 5, ROW);
			g.setColor(Color.WHITE);
			g.setFont(getFont().deriveFont(11f));
			g.drawString(e.title(), Math.max(4, a + 6), y + 12);
			g.setClip(all);
			g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_OFF);
		}

		private void paintHandles(Graphics2D g, int x0, int x1, int h) {
			g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
			g.setColor(EDGE);
			g.fillRect(x0, RULER, 1, h - RULER);
			g.fillRect(x1, RULER, 1, h - RULER);
			int mid = RULER + FILM/2;
			for (int x : new int[] {x0, x1}) {
				g.setColor(EDGE);
				g.fillRoundRect(x - 4, mid - 16, 9, 32, 8, 8);
				g.setColor(BACK);
				g.drawLine(x - 1, mid - 6, x - 1, mid + 6);
				g.drawLine(x + 1, mid - 6, x + 1, mid + 6);
			}
			String text = time((clip.end - clip.start)/clip.movie.fps);
			g.setFont(getFont().deriveFont(Font.BOLD, 11f));
			int tw = g.getFontMetrics().stringWidth(text) + 14;
			if (x1 - x0 > tw + 10) {
				g.setColor(EDGE);
				g.fillRoundRect((x0 + x1 - tw)/2, RULER + 4, tw, 18, 18, 18);
				g.setColor(BACK);
				g.drawString(text, (x0 + x1 - tw)/2 + 7, RULER + 17);
			}
			g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_OFF);
		}

		private void paintRuler(Graphics2D g, int w, int h) {
			double[] steps = {0.02, 0.05, 0.1, 0.2, 0.5, 1, 2, 5, 10, 15, 30, 60, 120, 300, 600, 900, 1800, 3600, 7200};
			double fps = clip.movie.fps, perSecond = fps/clip.perPixel, step = steps[steps.length - 1];
			for (double s : steps) {
				if (s*perSecond >= 90) {
					step = s;
					break;
				}
			}
			g.setFont(getFont().deriveFont(11f));
			for (long k = (long)Math.floor(clip.viewStart/fps/step); ; k++) {
				int x = xOf(k*step*fps);
				if (x > w) {
					break;
				}
				g.setColor(GRID);
				g.drawLine(x, 16, x, h);
				g.setColor(MUTED);
				g.drawString(step >= 1 ? time(k*step).replaceAll("\\.\\d+$", "") : time(k*step), x + 4, 15);
			}
		}
	}

	// ==================== Riquadro per posizionare un elemento ====================

	/** Un fotogramma con sopra un rettangolo da spostare e ridimensionare col mouse. box = {sinistra, alto, larghezza, altezza} in frazioni. */
	static final class Stage extends JPanel {
		private static final long serialVersionUID = 3847561029384756102L;
		private static final int EDGE_SIZE = 9;
		final double[] box = {0.1, 0.1, 0.8, 0.8};
		private final boolean sizable, inside;
		private double ratio;
		private BufferedImage back;
		private ObjIntConsumer<Graphics2D> over = (_, _) -> {
		};
		private Runnable changed = () -> {
		};

		/** inside = il rettangolo non può uscire dal quadro. */
		Stage(int w, int h, boolean sizable, boolean inside) {
			double k = Math.min(560.0/w, 380.0/h);
			setPreferredSize(new Dimension(even(w*k), even(h*k)));
			setMinimumSize(getPreferredSize());
			setMaximumSize(getPreferredSize());
			setBackground(Color.BLACK);
			this.sizable = sizable;
			this.inside = inside;
			MouseAdapter mouse = new MouseAdapter() {
				private int corner = -2;
				private Point from;
				private double[] old;

				@Override
				public void mousePressed(MouseEvent e) {
					corner = corner(e.getPoint());
					from = e.getPoint();
					old = box.clone();
				}

				@Override
				public void mouseDragged(MouseEvent e) {
					double dx = (double)(e.getX() - from.x)/getWidth(), dy = (double)(e.getY() - from.y)/getHeight();
					if (corner >= 0) {
						resize(corner, dx, dy, old);
					} else if (corner == -1) {
						box[0] = inside ? Math.max(0, Math.min(1 - box[2], old[0] + dx)) : Math.max(-box[2]/2, Math.min(1 - box[2]/2, old[0] + dx));
						box[1] = inside ? Math.max(0, Math.min(1 - box[3], old[1] + dy)) : Math.max(-box[3]/2, Math.min(1 - box[3]/2, old[1] + dy));
					}
					changed.run();
					repaint();
				}

				@Override
				public void mouseMoved(MouseEvent e) {
					int c = corner(e.getPoint());
					int[] shapes = {Cursor.NW_RESIZE_CURSOR, Cursor.NE_RESIZE_CURSOR, Cursor.SW_RESIZE_CURSOR, Cursor.SE_RESIZE_CURSOR};
					setCursor(Cursor.getPredefinedCursor(c >= 0 ? shapes[c] : c == -1 ? Cursor.MOVE_CURSOR : Cursor.DEFAULT_CURSOR));
				}
			};
			addMouseListener(mouse);
			addMouseMotionListener(mouse);
		}

		void paintWith(ObjIntConsumer<Graphics2D> painter) {
			over = painter;
		}

		void onChange(Runnable r) {
			changed = r;
		}

		void back(BufferedImage im) {
			back = im;
			repaint();
		}

		BufferedImage back() {
			return back;
		}

		private Rectangle pixels() {
			return new Rectangle((int)Math.round(box[0]*getWidth()), (int)Math.round(box[1]*getHeight()), (int)Math.round(box[2]*getWidth()), (int)Math.round(box[3]*getHeight()));
		}

		/** 0-3 = angolo, -1 = interno, -2 = fuori. */
		private int corner(Point p) {
			Rectangle r = pixels();
			for (int i = 0; i < 4 && sizable; i++) {
				if (Math.abs(p.x - r.x - i%2*r.width) <= EDGE_SIZE && Math.abs(p.y - r.y - i/2*r.height) <= EDGE_SIZE) {
					return i;
				}
			}
			return r.contains(p) ? -1 : -2;
		}

		/** Proporzione fissa tra larghezza e altezza in punti; 0 = libera. */
		void ratio(double r) {
			ratio = r;
			if (r > 0) {
				double cx = box[0] + box[2]/2, cy = box[1] + box[3]/2, k = r*getPreferredSize().height/getPreferredSize().width;
				box[2] = Math.min(inside ? 1 : 9, Math.sqrt(box[2]*box[3]*k));
				box[3] = box[2]/k;
				if (inside && box[3] > 1) {
					box[3] = 1;
					box[2] = k;
				}
				box[0] = inside ? Math.max(0, Math.min(1 - box[2], cx - box[2]/2)) : cx - box[2]/2;
				box[1] = inside ? Math.max(0, Math.min(1 - box[3], cy - box[3]/2)) : cy - box[3]/2;
			}
			changed.run();
			repaint();
		}

		private void resize(int c, double dx, double dy, double[] old) {
			boolean left = c%2 == 0, up = c < 2;
			double right = old[0] + old[2], low = old[1] + old[3], k = ratio*getHeight()/getWidth();
			double w = Math.max(0.03, old[2] + (left ? -dx : dx)), h = Math.max(0.03, old[3] + (up ? -dy : dy));
			double roomX = inside ? left ? right : 1 - old[0] : 9, roomY = inside ? up ? low : 1 - old[1] : 9;
			w = Math.min(w, roomX);
			h = Math.min(h, roomY);
			if (ratio > 0) {
				w = Math.min(Math.max(w, h*k), Math.min(roomX, roomY*k));
				h = w/k;
			}
			box[0] = left ? right - w : old[0];
			box[1] = up ? low - h : old[1];
			box[2] = w;
			box[3] = h;
		}

		@Override
		protected void paintComponent(Graphics g0) {
			super.paintComponent(g0);
			Graphics2D g = (Graphics2D)g0;
			g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
			g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
			if (back != null) {
				g.drawImage(back, 0, 0, getWidth(), getHeight(), null);
			}
			over.accept(g, getWidth());
			Rectangle r = pixels();
			g.setColor(EDGE);
			g.setStroke(new BasicStroke(1.5f));
			g.drawRect(r.x, r.y, r.width - 1, r.height - 1);
			for (int i = 0; i < 4 && sizable; i++) {
				g.fillRoundRect(r.x + i%2*r.width - 5, r.y + i/2*r.height - 5, 10, 10, 4, 4);
			}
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
				{"Unisci video…", "M1 3 L5 3 L9 8 L15 8 M1 13 L5 13 L9 8 M12 5 L15 8 L12 11"}, {"Guarda", "P4 2 14 8 4 14"}, {"Dividi in due", "M8 1 L8 15 M5 4 L1 8 L5 12 M11 4 L15 8 L11 12"},
				{"Fotogramma indietro", "P12 3 5 8 12 13 M3 3 L3 13"}, {"Fotogramma avanti", "P4 3 11 8 4 13 M13 3 L13 13"}, {"Ritocca", "M2 14 L10 6 M10 6 L13 1 L15 3 L10 6 M2 3 L5 3 M3 2 L3 5"},
				{"Scritta…", "M2 4 L2 2 L14 2 L14 4 M8 2 L8 14 M6 14 L10 14"}, {"Musica…", "M6 12 L6 2 L14 1 L14 10 F4 12 2 F12 10 2"}, {"Immagine…", "M1 2 L15 2 L15 14 L1 14 L1 2 M1 12 L6 7 L9 10 L11 8 L15 12 F11 5 1"},
				{"Ritaglia…", "M4 1 L4 12 L15 12 M1 4 L12 4 L12 15"}, {"Ruota", "M13 5 L13 1 M13 5 L9 5 M13 5 L10 3 L6 3 L3 6 L3 10 L6 13 L10 13 L13 10"}, {"Colori…", "O8 8 7 P8 1 13 3 15 8 13 13 8 15"},
				{"Termina e usa", "M2 8 L6 12 L14 4"}, {"Scarta", "M3 3 L13 13 M13 3 L3 13"}, {"Riporta a zero", "M6 2 L2 6 L6 10 M2 6 L10 6 L13 8 L13 11 L10 13 L6 13"},
				{"Apri…", "M1 13 L1 3 L6 3 L8 5 L14 5 L14 7 M1 13 L4 7 L16 7 L13 13 L1 13"}, {"Aggiungi file…", "M8 3 L8 13 M3 8 L13 8"},
				{"Registra…", "O8 8 6 F8 8 3"}, 				{"Converti più file…", "M2 5 L13 5 M10 2 L13 5 L10 8 M14 11 L3 11 M6 8 L3 11 L6 14"}, {"Salva con nome…", "M8 1 L8 10 M4 6 L8 10 L12 6 M2 11 L2 14 L14 14 L14 11"},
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
			g.setColor(c != null && !c.isEnabled() ? FAINT : strong ? BACK : ACCENT);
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
		private static final long serialVersionUID = 1029384756102938475L;
		static final String[][] PAGES = {
			{"Per cominciare",
				"<p>Con questo programma puoi tagliare, unire, accelerare, ritoccare e convertire i video.</p>"
				+ "<h2>In quattro passi</h2><ol>"
				+ "<li><b>Apri</b> uno o più video, oppure trascinali nella finestra. Compaiono nell'elenco a sinistra.</li>"
				+ "<li><b>Scegli il tratto</b> trascinando il mouse sulla striscia in basso. Se non scegli niente, si lavora su tutto il video.</li>"
				+ "<li><b>Modifica</b> con i riquadri a destra o con i menu.</li>"
				+ "<li><b>Salva con nome</b>, nel formato che preferisci.</li></ol>"
				+ "<h2>Le modifiche sono immediate</h2>"
				+ "<p>Il programma non tocca mai il file di partenza: ricorda che cosa hai chiesto e lo fa davvero solo quando salvi. Per questo il salvataggio richiede tempo, mentre tutto il resto no.</p>"
				+ "<p>Finché lavori non spostare e non cancellare i file originali. Ogni modifica si toglie con <b>Annulla</b> (Ctrl+Z).</p>"
				+ "<h2>Riprendere un altro giorno</h2>"
				+ "<p><b>File &gt; Salva progetto</b> conserva tutti i video aperti con le loro modifiche, senza creare un nuovo video.</p>"},
			{"Guardare e spostarsi",
				"<h2>Riproduzione</h2><ul>"
				+ "<li><b>Guarda</b> (barra spaziatrice, o clic sull'immagine) parte dal punto scelto. Se c'è un tratto selezionato, mostra solo quello.</li>"
				+ "<li>Premendo di nuovo metti in <b>Pausa</b>; <b>Ferma</b> torna all'inizio.</li>"
				+ "<li><b>A ciclo continuo</b> ripete il tratto finché non lo fermi.</li>"
				+ "<li>Le <b>frecce</b> spostano di un fotogramma, con Maiuscole di un secondo.</li></ul>"
				+ "<h2>Ingrandimento</h2><ul>"
				+ "<li>Rotella del mouse sulla striscia: ingrandisce o riduce attorno al puntatore.</li>"
				+ "<li>Maiuscole + rotella: scorre a destra e a sinistra.</li>"
				+ "<li><b>Mostra il tratto</b> e <b>Mostra tutto</b> adattano la vista.</li></ul>"
				+ "<h2>La striscia</h2><p>In alto ci sono le miniature, in mezzo le barre colorate degli elementi aggiunti (scritte, immagini, musica), in basso il suono. Le righe scure verticali sono i punti di taglio, i triangoli chiari le dissolvenze incrociate.</p>"
				+ "<p>L'immagine dell'anteprima è ridotta per essere fluida: il video salvato ha la qualità piena.</p>"},
			{"Tagliare",
				"<h2>Scegliere il tratto</h2><ul>"
				+ "<li>Trascina sulla striscia, poi sposta i due bordi arancioni: l'immagine mostra il fotogramma esatto.</li>"
				+ "<li>Oppure scrivi i tempi in <b>Inizio</b> e <b>Fine</b>, per esempio <code>1:23.5</code>, <code>83,5</code> o <code>1:02:03</code>.</li>"
				+ "<li><b>Segna qui</b>, durante la riproduzione, prende il punto che stai vedendo.</li></ul>"
				+ "<h2>Che cosa farne</h2><ul>"
				+ "<li><b>Mantieni solo il tratto</b>: butta via tutto il resto.</li>"
				+ "<li><b>Elimina il tratto</b>: lo toglie e riavvicina le due parti.</li>"
				+ "<li><b>Estrai</b>: ne fa un nuovo video e lascia com'è quello di partenza.</li></ul>"
				+ "<p>Nel menu Modifica trovi anche Taglia, Copia e Incolla (valgono anche tra video diversi) e <b>Dividi in due</b>.</p>"
				+ "<h2>Tagliare senza ricodificare</h2>"
				+ "<p>Se hai fatto solo un taglio, <b>File &gt; Salva senza ricodificare</b> copia i dati così come sono: bastano pochi secondi e la qualità resta identica. In cambio il video può cominciare qualche secondo prima del punto scelto, perché si può partire solo da un fotogramma completo.</p>"},
			{"Cambiare velocità",
				"<p>Usa il cursore, scrivi il valore (2 = doppia velocità, 0,5 = metà) oppure scrivi in <b>Nuova durata</b> quanto deve durare il risultato.</p>"
				+ "<h2>Il suono</h2><ul>"
				+ "<li><b>Mantieni le frequenze originali</b>: una voce accelerata resta la stessa voce.</li>"
				+ "<li><b>Cambia anche le frequenze</b>: come un nastro. Accelerando diventa più acuto, rallentando più grave.</li></ul>"
				+ "<h2>Consigli</h2><ul>"
				+ "<li>Con <b>Anteprima</b> guardi il risultato prima di applicarlo.</li>"
				+ "<li>Rallentando molto, i fotogrammi si ripetono e il movimento va a scatti: vengono meglio i video girati a 60 o più fotogrammi al secondo.</li>"
				+ "<li><b>Immagine &gt; Fermo immagine</b> blocca un fotogramma per i secondi che vuoi.</li>"
				+ "<li><b>Immagine &gt; Al contrario</b> fa scorrere tutto all'indietro.</li></ul>"},
			{"Unire più video",
				"<p>Apri i video (anche foto) e premi <b>Unisci video</b>. Nella finestra puoi cambiare l'ordine, togliere quelli che non servono, duplicarne uno o aggiungere altri file.</p>"
				+ "<h2>Uno dopo l'altro</h2>"
				+ "<p>Con stacco netto, con <b>dissolvenza incrociata</b> (uno sfuma nel successivo) o <b>passando dal nero</b>.</p>"
				+ "<p>Il risultato prende la forma del primo video dell'elenco. Gli altri vi entrano interi, con bande nere se la forma è diversa.</p>"
				+ "<h2>Affiancati</h2>"
				+ "<p>Si vedono insieme, ciascuno in una casella. Per mettere un video piccolo in un angolo di un altro usa invece <b>Inserisci &gt; Video nel video</b>.</p>"
				+ "<h2>Volume</h2>"
				+ "<p>Fai doppio clic sulla colonna <b>Volume (dB)</b> per cambiarlo: <code>-6</code> dimezza il livello, <code>-80</code> lo toglie.</p>"
				+ "<p>Con le foto ottieni una presentazione: ognuna dura 5 secondi, che puoi cambiare prima di unirle con <b>Nuova durata</b>.</p>"},
			{"Scritte, immagini, musica",
				"<p>Dal menu <b>Inserisci</b> aggiungi elementi sopra il video. Compaiono come barre colorate sulla striscia: <b>fai clic su una barra</b> per modificarla, spostarla o toglierla.</p><ul>"
				+ "<li><b>Scritta</b>: trascinala nel punto che vuoi e scegli carattere, colore e contorno.</li>"
				+ "<li><b>Sottotitoli</b>: legge un file <code>.srt</code> e crea tutte le scritte da solo.</li>"
				+ "<li><b>Immagine</b>: un logo o una foto. Le parti trasparenti dei PNG restano trasparenti.</li>"
				+ "<li><b>Video nel video</b>: uno dei video aperti, in un riquadro.</li>"
				+ "<li><b>Zona sfocata</b>: nasconde una targa, un indirizzo, un volto fermo. La zona non segue ciò che si muove: per quello usane più d'una, in tratti brevi.</li>"
				+ "<li><b>Musica</b>: un brano in sottofondo, che può ripetersi e sfumare. Nella stessa finestra puoi abbassare o togliere l'audio del video.</li></ul>"
				+ "<p>Se prima selezioni un tratto, l'elemento dura quanto il tratto. I tempi si possono sempre correggere nella finestra.</p>"},
			{"Ritoccare",
				"<h2>Sul tratto selezionato, o su tutto</h2><ul>"
				+ "<li><b>Colori</b>: luminosità, contrasto, colore, temperatura e nitidezza, con l'effetto visibile mentre muovi i cursori.</li>"
				+ "<li><b>Dissolvenza</b> in entrata e in uscita: immagine e suono compaiono o svaniscono poco a poco.</li>"
				+ "<li><b>Volume</b>, <b>Normalizza</b>, <b>Togli l'audio</b> e <b>Riduci il fruscio</b>, dal menu Audio.</li>"
				+ "<li><b>Ruota</b> e <b>Specchia</b>. Con un tratto selezionato il quadro resta com'è, altrimenti gira tutto il video.</li></ul>"
				+ "<h2>Sempre su tutto il video</h2><ul>"
				+ "<li><b>Ritaglia</b>: tiene solo una parte dell'immagine.</li>"
				+ "<li><b>Forma del quadro</b>: per esempio da orizzontale a verticale per il telefono, con bande nere oppure tagliando i bordi.</li></ul>"
				+ "<p><b>Immagine &gt; Salva questo fotogramma</b> ne fa una foto alla qualità piena.</p>"},
			{"Salvare e convertire",
				"<p><b>Salva con nome</b> salva il video in uso. <b>Converti più file</b> cambia formato a molti file insieme e non sostituisce mai quelli già presenti. <b>File &gt; Salva solo l'audio</b> ne fa un MP3 o un altro file audio.</p>"
				+ "<h2>Quale formato scegliere</h2>"
				+ "<table cellpadding='5' cellspacing='0' width='100%'>"
				+ "<tr><td><b>MP4 (H.264)</b></td><td>Si apre ovunque. La scelta giusta se non hai esigenze particolari.</td></tr>"
				+ "<tr><td><b>MP4 (H.265, AV1)</b></td><td>File molto più piccoli, ma il salvataggio è più lento e i dispositivi vecchi non li aprono.</td></tr>"
				+ "<tr><td><b>MKV, WEBM</b></td><td>MKV per l'archivio, WEBM per le pagine web.</td></tr>"
				+ "<tr><td><b>MOV (ProRes)</b></td><td>File enormi, per continuare il lavoro in un programma professionale.</td></tr>"
				+ "<tr><td><b>AVI, WMV</b></td><td>Per programmi o apparecchi che li richiedono.</td></tr>"
				+ "<tr><td><b>GIF</b></td><td>Animazioni brevi senza audio: se non scegli altro, 360 punti e 15 fotogrammi al secondo.</td></tr></table>"
				+ "<h2>Qualità</h2>"
				+ "<p><b>Buona</b> va bene quasi sempre. Con <b>Scelgo quanto deve pesare</b> indichi i megabyte, comodo per gli allegati: il risultato può scostarsi di poco. Se il video è lungo riduci anche le dimensioni a 720 o 480.</p>"
				+ "<p>Aumentare dimensioni o fotogrammi non aggiunge dettagli che non c'erano.</p>"},
			{"Registrare",
				"<p>Premi <b>Registra</b> e scegli lo schermo oppure una webcam, con o senza microfono. Durante la ripresa dello schermo la finestra principale si riduce a icona e resta solo un piccolo riquadro con il tempo.</p>"
				+ "<ul><li><b>Termina e usa</b> mette la registrazione nell'elenco. Il file viene conservato nella cartella indicata nella finestra.</li>"
				+ "<li>Si registra il microfono, non il suono prodotto dal computer.</li>"
				+ "<li>Su macOS la prima volta il sistema chiede il permesso di registrare lo schermo.</li>"
				+ "<li>Su alcuni Linux recenti (Wayland) lo schermo risulta nero: è un limite del sistema.</li></ul>"},
			{"Scorciatoie",
				"<table cellpadding='5' cellspacing='0' width='100%'>"
				+ "<tr><td><b>Barra spaziatrice</b></td><td>Guarda o mette in pausa</td></tr>"
				+ "<tr><td><b>Freccia destra, sinistra</b></td><td>Un fotogramma avanti o indietro (un secondo con Maiusc)</td></tr>"
				+ "<tr><td><b>Inizio, Fine</b></td><td>Va al principio o alla fine</td></tr>"
				+ "<tr><td><b>I, O</b></td><td>Segna qui l'inizio o la fine del tratto</td></tr>"
				+ "<tr><td><b>Ctrl+O</b></td><td>Apri</td></tr>"
				+ "<tr><td><b>Ctrl+S</b></td><td>Salva con nome</td></tr>"
				+ "<tr><td><b>Ctrl+Maiusc+S</b></td><td>Salva solo il tratto selezionato</td></tr>"
				+ "<tr><td><b>Ctrl+Z, Ctrl+Y</b></td><td>Annulla, ripristina</td></tr>"
				+ "<tr><td><b>Ctrl+X, Ctrl+C, Ctrl+V</b></td><td>Taglia, copia, incolla</td></tr>"
				+ "<tr><td><b>Ctrl+A</b></td><td>Seleziona tutto (anche con doppio clic)</td></tr>"
				+ "<tr><td><b>Ctrl+T</b></td><td>Mantieni solo il tratto</td></tr>"
				+ "<tr><td><b>Canc</b></td><td>Elimina il tratto</td></tr>"
				+ "<tr><td><b>Ctrl+E</b></td><td>Estrai il tratto in un nuovo video</td></tr>"
				+ "<tr><td><b>Ctrl+D</b></td><td>Duplica il video</td></tr>"
				+ "<tr><td><b>F2, Ctrl+W</b></td><td>Rinomina, chiudi il video</td></tr>"
				+ "<tr><td><b>Maiusc + clic</b></td><td>Allunga la selezione fino al punto scelto</td></tr>"
				+ "<tr><td><b>F1</b></td><td>Questa guida</td></tr></table>"},
			{"Se qualcosa non funziona",
				"<h2>Manca FFmpeg</h2>"
				+ "<p>Il programma lo usa per leggere e scrivere tutti i video. È gratuito e si installa una volta sola, da un terminale:</p>"
				+ "<p>Windows: <code>winget install ffmpeg</code><br>macOS: <code>brew install ffmpeg</code><br>Linux: <code>sudo apt install ffmpeg</code></p>"
				+ "<p>Poi riavvia il programma da un nuovo terminale. Se non lo trova, indica tu il file con <b>File &gt; Imposta FFmpeg</b>. Accanto a <code>ffmpeg</code> deve esserci anche <code>ffprobe</code>, che di solito viene installato insieme.</p>"
				+ "<h2>L'anteprima va a scatti</h2>"
				+ "<p>Succede con i video 4K su computer non recenti: rimpicciolisci la finestra. Il video salvato sarà fluido comunque.</p>"
				+ "<h2>Il salvataggio è lento</h2>"
				+ "<p>H.264 è il più rapido, H.265 e AV1 i più lenti. Anche ridurre le dimensioni aiuta. Se hai fatto solo un taglio, usa <b>Salva senza ricodificare</b>.</p>"
				+ "<h2>Un formato non compare nell'elenco</h2>"
				+ "<p>La tua copia di FFmpeg non sa scriverlo: installa quella completa con i comandi qui sopra.</p>"
				+ "<h2>Manca un file usato da questo video</h2>"
				+ "<p>Hai spostato o rinominato un originale: rimettilo dov'era e riprova.</p>"
				+ "<h2>Un lavoro dura troppo</h2>"
				+ "<p>Premi <b>Interrompi</b>: il file incompleto viene cancellato e il montaggio resta com'era.</p>"}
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
	private int head = -1, shown;
	private boolean paused, syncing;
	private Guide guide;
	private Movie clipboard;
	private final ScreenPanel screen = new ScreenPanel();
	private final Stills stills = new Stills(screen::show);
	private final TimePanel line = new TimePanel();
	private final JScrollBar scroll = new JScrollBar(JScrollBar.HORIZONTAL);
	private final JTextField startField = new JTextField(8), endField = new JTextField(8), durationField = new JTextField(8);
	private final JCheckBox toEnd = new JCheckBox("Fino alla fine");
	private final JLabel selectionLabel = new JLabel(" "), clockLabel = new JLabel("0:00.000"), infoLabel = new JLabel(" "), oldDuration = new JLabel(" ");
	private final JButton playButton = new JButton("Guarda");
	private final JCheckBox loopBox = new JCheckBox("A ciclo continuo");
	private final JSlider speedSlider = new JSlider(-300, 300, 0);
	private final JSpinner speedSpinner = new JSpinner(new SpinnerNumberModel(1.0, 0.1, 10.0, 0.05));
	private final JRadioButton keepPitch = new JRadioButton("Mantieni le frequenze originali", true), movePitch = new JRadioButton("Cambia anche le frequenze (come un nastro)");
	private final List<JComponent> needClip = new ArrayList<>(), needSelection = new ArrayList<>();
	private JMenuItem undoItem, redoItem, pasteItem;
	private JButton undoButton, redoButton;
	private Options lastVideo = new Options(), lastSound = new Options();
	private File lastFolder = new File(Tool.PREFS.get("folder", System.getProperty("user.home")));

	public VideoEditor() {
		super("Editor video");
		setIconImages(Arrays.asList(Glyph.app(16), Glyph.app(32), Glyph.app(64), Glyph.app(128)));
		setDefaultCloseOperation(DO_NOTHING_ON_CLOSE);
		addWindowListener(new WindowAdapter() {
			@Override
			public void windowClosing(WindowEvent e) {
				quit();
			}
		});
		setJMenuBar(menus());
		JPanel cards = new JPanel();
		cards.setLayout(new BoxLayout(cards, BoxLayout.Y_AXIS));
		cards.setBorder(BorderFactory.createEmptyBorder(6, 6, 6, 8));
		for (JComponent c : Arrays.asList(cutCard(), speedCard(), touchCard())) {
			c.setAlignmentX(LEFT_ALIGNMENT);
			cards.add(c);
			cards.add(Box.createVerticalStrut(8));
		}
		JPanel top = new JPanel(new BorderLayout());
		top.add(cards, BorderLayout.NORTH);
		JScrollPane side = new JScrollPane(top, JScrollPane.VERTICAL_SCROLLBAR_AS_NEEDED, JScrollPane.HORIZONTAL_SCROLLBAR_NEVER);
		side.setBorder(null);
		side.getVerticalScrollBar().setUnitIncrement(18);
		side.setPreferredSize(new Dimension(cards.getPreferredSize().width + 20, 300));
		JPanel middle = new JPanel(new BorderLayout());
		middle.add(screen);
		middle.add(transport(), BorderLayout.SOUTH);
		JSplitPane split = new JSplitPane(JSplitPane.HORIZONTAL_SPLIT, listPanel(), middle);
		split.setDividerLocation(215);
		split.setBorder(null);
		split.setDividerSize(6);
		JPanel upper = new JPanel(new BorderLayout());
		upper.add(split);
		upper.add(side, BorderLayout.EAST);
		JPanel time = new JPanel(new BorderLayout());
		time.add(line);
		time.add(scroll, BorderLayout.SOUTH);
		time.setMinimumSize(new Dimension(300, 150));
		JSplitPane whole = new JSplitPane(JSplitPane.VERTICAL_SPLIT, upper, time);
		whole.setResizeWeight(1);
		whole.setBorder(null);
		whole.setDividerSize(6);
		infoLabel.setForeground(MUTED);
		infoLabel.setBorder(BorderFactory.createEmptyBorder(3, 10, 5, 10));
		add(toolbar(), BorderLayout.NORTH);
		add(whole);
		add(infoLabel, BorderLayout.SOUTH);
		scroll.addAdjustmentListener(_ -> {
			if (!syncing && clip != null) {
				clip.viewStart = scroll.getValue()*clip.perPixel;
				line.fixView();
			}
		});
		installDrop();
		installKeys();
		new Timer(30, _ -> tick()).start();
		Rectangle room = GraphicsEnvironment.getLocalGraphicsEnvironment().getMaximumWindowBounds();
		setSize(Math.min(1400, room.width), Math.min(900, room.height));
		setMinimumSize(new Dimension(1100, 600));
		setLocationRelativeTo(null);
		refresh();
	}

	// ---------- Costruzione dell'interfaccia ----------

	private JMenuBar menus() {
		JMenuBar bar = new JMenuBar();
		JMenu file = menu(bar, "File");
		item(file, "Apri…", "ctrl O", null, this::open);
		item(file, "Registra schermo o webcam…", null, null, this::record);
		file.addSeparator();
		item(file, "Salva con nome…", "ctrl S", needClip, () -> export(false, false));
		item(file, "Salva solo il tratto selezionato…", "ctrl shift S", needSelection, () -> export(true, false));
		item(file, "Salva senza ricodificare (solo tagli)…", null, needClip, this::exportCopy);
		item(file, "Salva solo l'audio…", null, needClip, () -> export(clip.hasSelection(), true));
		item(file, "Converti più file…", null, null, this::convert);
		file.addSeparator();
		item(file, "Apri progetto…", null, null, this::openProject);
		item(file, "Salva progetto…", null, needClip, this::saveProject);
		file.addSeparator();
		item(file, "Rinomina…", "F2", needClip, this::rename);
		item(file, "Chiudi questo video", "ctrl W", needClip, this::closeClip);
		item(file, "Imposta FFmpeg…", null, null, () -> askFfmpeg("FFmpeg serve per leggere e scrivere i video."));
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
		item(edit, "Estrai il tratto in un nuovo video", "ctrl E", needSelection, this::extractRange);
		item(edit, "Dividi in due nel punto scelto", null, needClip, this::splitClip);
		edit.addSeparator();
		item(edit, "Seleziona tutto", "ctrl A", needClip, () -> select(0, clip.movie.length, shown));
		item(edit, "Duplica questo video", "ctrl D", needClip, () -> addClip(new Clip(clip.name + " (copia)", clip.source, clip.movie, true)));
		JMenu add = menu(bar, "Inserisci");
		item(add, "Scritta…", null, needClip, () -> insertExtra(Kind.TEXT));
		item(add, "Sottotitoli da un file .srt…", null, needClip, this::insertSubtitles);
		item(add, "Immagine o logo…", null, needClip, () -> insertExtra(Kind.IMAGE));
		item(add, "Video nel video…", null, needClip, () -> insertExtra(Kind.VIDEO));
		item(add, "Zona sfocata…", null, needClip, () -> insertExtra(Kind.BLUR));
		item(add, "Musica o altro audio…", null, needClip, () -> insertExtra(Kind.SOUND));
		add.addSeparator();
		item(add, "Togli tutti gli elementi aggiunti", null, needClip, this::clearExtras);
		JMenu image = menu(bar, "Immagine");
		item(image, "Colori…", null, needClip, this::colors);
		item(image, "Bianco e nero", null, needClip, () -> pieces(p -> p.color = -100));
		item(image, "Togli i ritocchi ai colori", null, needClip, () -> pieces(p -> p.bright = p.contrast = p.color = p.warm = p.sharp = 0));
		image.addSeparator();
		item(image, "Ruota a destra", null, needClip, () -> turn(1));
		item(image, "Ruota a sinistra", null, needClip, () -> turn(3));
		item(image, "Capovolgi (mezzo giro)", null, needClip, () -> turn(2));
		item(image, "Specchia", null, needClip, () -> pieces(p -> {
			p.x = 1 - p.x - p.w;
			p.mirror();
		}));
		item(image, "Ritaglia…", null, needClip, this::crop);
		item(image, "Forma del quadro (16:9, 9:16…)…", null, needClip, this::shape);
		image.addSeparator();
		item(image, "Dissolvenza in entrata…", null, needClip, () -> fade(true));
		item(image, "Dissolvenza in uscita…", null, needClip, () -> fade(false));
		item(image, "Fermo immagine…", null, needClip, this::freeze);
		item(image, "Al contrario", null, needClip, () -> effect(clip.movie.reverse(clip.from(), clip.to())));
		image.addSeparator();
		item(image, "Salva questo fotogramma…", null, needClip, this::saveFrame);
		JMenu sound = menu(bar, "Audio");
		item(sound, "Volume…", null, needClip, () -> number("Volume", "Variazione in decibel (negativa = più basso):", 3, -60, 40, 0.5, v -> gain(Math.pow(10, v/20))));
		item(sound, "Normalizza (volume massimo senza distorsione)", null, needClip, this::normalize);
		item(sound, "Togli l'audio", null, needClip, () -> gain(0));
		item(sound, "Riduci il fruscio", null, needClip, () -> pieces(p -> p.clean = true));
		item(sound, "Rimetti l'audio originale", null, needClip, () -> pieces(p -> {
			p.gain0 = p.gain1 = 1;
			p.clean = false;
		}));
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
		b.setForeground(b.isEnabled() ? BACK : FAINT);
		b.addPropertyChangeListener("enabled", _ -> b.setForeground(b.isEnabled() ? BACK : FAINT));
		return b;
	}

	private JComponent toolbar() {
		JPanel p = new JPanel(new FlowLayout(FlowLayout.LEFT, 6, 8));
		accent(button(p, "Apri…", "Apri uno o più video o foto (Ctrl+O)", null, this::open));
		button(p, "Registra…", "Registra lo schermo o la webcam", null, this::record);
		button(p, "Unisci video…", "Crea un video da due o più altri", needClip, this::merge);
		button(p, "Converti più file…", "Cambia formato a molti file insieme", null, this::convert);
		button(p, "Salva con nome…", "Salva nel formato che preferisci (Ctrl+S)", needClip, () -> export(false, false));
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
		list.setFixedCellHeight(54);
		list.setBackground(BACK);
		list.setCellRenderer((_, c, _, on, _) -> {
			JLabel name = new JLabel(c.name), info = new JLabel(time(c.movie.seconds()).replaceAll("\\.\\d+$", "") + (c.dirty ? "  da salvare" : "  " + c.movie.w + "×" + c.movie.h));
			name.setForeground(TEXT);
			name.setFont(name.getFont().deriveFont(on ? Font.BOLD : Font.PLAIN));
			info.setForeground(c.dirty ? EDGE : MUTED);
			info.setFont(info.getFont().deriveFont(11f));
			JPanel words = new JPanel(new GridLayout(2, 1));
			words.setOpaque(false);
			words.add(name);
			words.add(info);
			JPanel cell = new JPanel(new BorderLayout(8, 0));
			cell.add(new JLabel(new ImageIcon(small(c))), BorderLayout.WEST);
			cell.add(words);
			cell.setBackground(on ? RAISED : BACK);
			cell.setBorder(BorderFactory.createCompoundBorder(BorderFactory.createMatteBorder(0, 3, 0, 0, on ? ACCENT : BACK), BorderFactory.createEmptyBorder(6, 6, 6, 4)));
			cell.setToolTipText(c.source == null ? c.name : c.source.getPath());
			return cell;
		});
		list.addListSelectionListener(_ -> {
			if (list.getSelectedValue() != clip) {
				stop();
				clip = list.getSelectedValue();
				shown = clip == null ? 0 : clip.start;
				screen.show(null);
				refresh();
			}
		});
		JPanel p = new JPanel(new BorderLayout(0, 4));
		p.setBorder(BorderFactory.createEmptyBorder(8, 10, 10, 4));
		JLabel title = new JLabel("Video aperti");
		title.setForeground(MUTED);
		p.add(title, BorderLayout.NORTH);
		p.add(new JScrollPane(list, JScrollPane.VERTICAL_SCROLLBAR_AS_NEEDED, JScrollPane.HORIZONTAL_SCROLLBAR_NEVER));
		p.setMinimumSize(new Dimension(150, 100));
		return p;
	}

	/** La figurina di un video nell'elenco. */
	private BufferedImage small(Clip c) {
		BufferedImage out = new BufferedImage(56, 40, BufferedImage.TYPE_INT_RGB);
		Piece p = c.movie.pieces.get(0);
		BufferedImage im = p.media == null || p.media.video < 0 ? null : p.media.thumb(p.in, 1, list::repaint);
		if (im != null) {
			double k = Math.max(56.0/im.getWidth(), 40.0/im.getHeight());
			Graphics2D g = out.createGraphics();
			g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
			g.translate(28, 20);
			g.rotate(Math.PI/2*p.turns);
			g.drawImage(im, (int)(-im.getWidth()*k/2), (int)(-im.getHeight()*k/2), (int)(im.getWidth()*k), (int)(im.getHeight()*k), null);
			g.dispose();
		}
		return out;
	}

	private JComponent transport() {
		JPanel p = new JPanel(new FlowLayout(FlowLayout.LEFT, 6, 6));
		playButton.addActionListener(_ -> togglePlay());
		playButton.setToolTipText("Barra spaziatrice");
		playButton.setIcon(Glyph.of("Guarda"));
		playButton.setIconTextGap(7);
		accent(playButton);
		playButton.setPreferredSize(new Dimension(112, playButton.getPreferredSize().height));
		needClip.add(playButton);
		p.add(playButton);
		small(button(p, "Ferma", "Ferma e torna all'inizio", needClip, this::stopPlaying));
		small(button(p, "Fotogramma indietro", "Un fotogramma indietro (freccia sinistra)", needClip, () -> move(-1)));
		small(button(p, "Fotogramma avanti", "Un fotogramma avanti (freccia destra)", needClip, () -> move(1)));
		clockLabel.setFont(new Font(Font.MONOSPACED, Font.BOLD, 20));
		clockLabel.setBorder(BorderFactory.createEmptyBorder(0, 4, 0, 4));
		clockLabel.setForeground(ACCENT);
		p.add(clockLabel);
		small(button(p, "Ingrandisci", "Ingrandisci la striscia (rotella del mouse)", needClip, () -> line.zoom(0.5, line.getWidth()/2)));
		small(button(p, "Riduci", "Riduci la striscia (rotella del mouse)", needClip, () -> line.zoom(2, line.getWidth()/2)));
		small(button(p, "Mostra il tratto", "Ingrandisci il tratto selezionato", needSelection, () -> line.show(clip.start, clip.end)));
		small(button(p, "Mostra tutto", "Mostra tutto il video sulla striscia", needClip, () -> line.show(0, clip.movie.length)));
		loopBox.addActionListener(_ -> player.loop = loopBox.isSelected());
		p.add(loopBox);
		return p;
	}

	/** Pulsante con la sola icona: il nome resta nel suggerimento. */
	private static void small(JButton b) {
		b.getAccessibleContext().setAccessibleName(b.getText());
		b.setText(null);
		b.setMargin(new Insets(0, 0, 0, 0));
		b.setPreferredSize(new Dimension(40, 34));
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
				select(clip.start < clip.movie.length ? clip.start : 0, clip.movie.length, shown);
			}
		});
		needClip.addAll(Arrays.asList(startField, endField, toEnd));
		JPanel first = row(new JLabel("Inizio"), startField), second = row(new JLabel("Fine  "), endField);
		button(first, "Segna qui", "Usa come inizio il punto che stai guardando (I)", needClip, () -> mark(true));
		button(second, "Segna qui", "Usa come fine il punto che stai guardando (O)", needClip, () -> mark(false));
		second.add(toEnd);
		JPanel actions = row(), more = row();
		accent(button(actions, "Mantieni solo il tratto", "Butta via tutto il resto (Ctrl+T)", needSelection, this::keepRange));
		button(more, "Elimina il tratto", "Toglie il tratto e riavvicina il resto (Canc)", needSelection, this::deleteRange);
		button(actions, "Estrai", "Crea un nuovo video con il tratto (Ctrl+E)", needSelection, this::extractRange);
		button(more, "Dividi in due", "Crea due video, prima e dopo il punto scelto", needClip, this::splitClip);
		p.add(first);
		p.add(second);
		selectionLabel.setForeground(MUTED);
		p.add(row(selectionLabel));
		p.add(actions);
		p.add(more);
		return p;
	}

	private JComponent speedCard() {
		JPanel p = cardPanel("Velocità");
		ButtonGroup group = new ButtonGroup();
		group.add(keepPitch);
		group.add(movePitch);
		Hashtable<Integer, JLabel> labels = new Hashtable<>();
		String[] names = {"⅛×", "¼×", "½×", "1×", "2×", "4×", "8×"};
		for (int i = 0; i < names.length; i++) {
			labels.put(-300 + 100*i, new JLabel(names[i]));
		}
		speedSlider.setLabelTable(labels);
		speedSlider.setPaintLabels(true);
		speedSlider.setPreferredSize(new Dimension(236, 42));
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
			if (clip != null && wanted > 0 && photo()) {
				stretchPhoto(wanted);
			} else if (clip != null && wanted > 0) {
				setSpeed(Math.max(0.1, Math.min(10, (clip.to() - clip.from())/clip.movie.fps/wanted)));
			} else if (clip != null) {
				syncFields();
			}
		});
		oldDuration.setForeground(MUTED);
		durationField.setToolTipText("Puoi anche scrivere qui la durata che vuoi ottenere");
		movePitch.setToolTipText("Accelerando il suono diventa più acuto, rallentando più grave");
		needClip.addAll(Arrays.asList(speedSlider, speedSpinner, durationField, keepPitch, movePitch));
		JPanel actions = row();
		accent(button(actions, "Applica la velocità", "Al tratto selezionato oppure a tutto il video", needClip, this::applySpeed));
		button(actions, "Anteprima", "Mostra il risultato senza applicarlo", needClip, this::previewSpeed);
		p.add(row(speedSlider, speedSpinner));
		p.add(row(keepPitch));
		p.add(row(movePitch));
		p.add(row(new JLabel("Nuova durata"), durationField, oldDuration));
		p.add(actions);
		return p;
	}

	private JComponent touchCard() {
		JPanel p = cardPanel("Ritocca");
		JPanel grid = new JPanel(new GridLayout(0, 3, 6, 6));
		grid.setOpaque(false);
		button(grid, "Scritta…", "Aggiunge un titolo o una didascalia", needClip, () -> insertExtra(Kind.TEXT));
		button(grid, "Musica…", "Aggiunge un brano o un'altra voce", needClip, () -> insertExtra(Kind.SOUND));
		button(grid, "Immagine…", "Aggiunge un logo o una foto sopra il video", needClip, () -> insertExtra(Kind.IMAGE));
		button(grid, "Ritaglia…", "Tiene solo una parte dell'immagine", needClip, this::crop);
		button(grid, "Ruota", "Un quarto di giro a destra", needClip, () -> turn(1));
		button(grid, "Colori…", "Luminosità, contrasto, colore, nitidezza", needClip, this::colors);
		JPanel r = row(grid);
		p.add(r);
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

	/** Tasti senza Ctrl: valgono solo quando non si sta scrivendo in un campo. */
	private void installKeys() {
		KeyboardFocusManager.getCurrentKeyboardFocusManager().addKeyEventDispatcher(e -> {
			Component c = e.getComponent();
			boolean writing = c instanceof javax.swing.text.JTextComponent, moves = c instanceof JSlider || c instanceof JRadioButton || c instanceof JList;
			if (!isActive() || clip == null || writing || e.isControlDown() || e.isAltDown() || e.isMetaDown()) {
				return false;
			}
			Runnable action;
			switch (e.getKeyCode()) {
				case KeyEvent.VK_SPACE:
					action = this::togglePlay;
					break;
				case KeyEvent.VK_LEFT:
				case KeyEvent.VK_RIGHT:
					int way = e.getKeyCode() == KeyEvent.VK_LEFT ? -1 : 1;
					action = moves ? null : () -> move(way*(e.isShiftDown() ? (int)Math.round(clip.movie.fps) : 1));
					break;
				case KeyEvent.VK_HOME:
					action = moves ? null : () -> move(-clip.movie.length);
					break;
				case KeyEvent.VK_END:
					action = moves ? null : () -> move(clip.movie.length);
					break;
				case KeyEvent.VK_I:
					action = () -> mark(true);
					break;
				case KeyEvent.VK_O:
					action = () -> mark(false);
					break;
				default:
					action = null;
			}
			if (action != null && e.getID() == KeyEvent.KEY_PRESSED) {
				action.run();
			}
			return action != null;
		});
	}

	// ---------- Stato dell'interfaccia ----------

	/** Aggiorna tutto dopo un cambio di video o una modifica. */
	private void refresh() {
		boolean has = clip != null;
		needClip.forEach(c -> c.setEnabled(has));
		undoItem.setEnabled(has && !clip.undo.isEmpty());
		redoItem.setEnabled(has && !clip.redo.isEmpty());
		undoButton.setEnabled(undoItem.isEnabled());
		redoButton.setEnabled(redoItem.isEnabled());
		pasteItem.setEnabled(has && clipboard != null);
		scroll.setEnabled(has);
		infoLabel.setText(has ? describe() : Tool.ffmpeg == null ? "FFmpeg non trovato: serve per aprire i video (File > Imposta FFmpeg)." : "Pronto.");
		if (has) {
			clip.movie.sources().forEach(m -> m.listen(line::repaint));
			select(clip.start, clip.end, shown);
			line.fixView();
		} else {
			needSelection.forEach(c -> c.setEnabled(false));
			for (JTextField f : Arrays.asList(startField, endField, durationField)) {
				f.setText("");
			}
			selectionLabel.setText(" ");
			oldDuration.setText(" ");
			toEnd.setSelected(false);
			clockLabel.setText("0:00.000");
			line.repaint();
			screen.repaint();
		}
		list.repaint();
	}

	private String describe() {
		Movie m = clip.movie;
		Media first = m.pieces.get(0).media;
		String codec = first == null || first.picture ? "" : "   |   " + first.codec + (first.audio >= 0 ? " + " + first.sound : ", senza audio");
		return clip.name + "   |   durata " + time(m.seconds()) + "   |   " + m.w + "×" + m.h + "   |   " + String.format("%.2f", m.fps).replaceAll("[.,]00$", "") + " fotogrammi al secondo" + codec;
	}

	/** Cambia il tratto selezionato; look è il fotogramma da mostrare. */
	private void select(int from, int to, int look) {
		clip.start = clamp(from, 0, clip.movie.length);
		clip.end = clamp(to, clip.start, clip.movie.length);
		shown = clamp(look, 0, clip.movie.length - 1);
		if (!player.isPlaying() && paused) {
			stop();
		}
		boolean sel = clip.hasSelection();
		needSelection.forEach(c -> c.setEnabled(sel));
		toEnd.setSelected(sel && clip.end == clip.movie.length);
		endField.setEnabled(!toEnd.isSelected());
		syncFields();
		showStill();
		line.repaint();
	}

	private void showStill() {
		if (clip == null) {
			stills.forget();
			screen.repaint();
		} else if (!player.isPlaying()) {
			Dimension d = screen.size(clip.movie);
			stills.ask(clip.movie, shown, d.width, d.height);
		}
	}

	private void syncFields() {
		double fps = clip.movie.fps;
		startField.setText(time(clip.start/fps));
		endField.setText(time(clip.end/fps));
		selectionLabel.setText(clip.hasSelection() ? "Tratto selezionato: " + time((clip.end - clip.start)/fps) : "Nessun tratto: trascina sulla striscia o scrivi i tempi");
		durationField.setText(time((clip.to() - clip.from())/fps/speed()));
		oldDuration.setText((clip.hasSelection() ? "solo il tratto (ora " : "tutto (ora ") + time((clip.to() - clip.from())/fps) + ")");
		if (headClip != clip) {
			clockLabel.setText(time(shown/fps));
		}
	}

	private void syncScroll(double visible) {
		syncing = true;
		scroll.setValues((int)(clip.viewStart/clip.perPixel), (int)(visible/clip.perPixel), 0, (int)Math.ceil(clip.movie.length/clip.perPixel));
		scroll.setUnitIncrement(40);
		scroll.setBlockIncrement(Math.max(1, line.getWidth()*9/10));
		syncing = false;
	}

	private void fieldsChanged() {
		if (clip == null) {
			return;
		}
		double s = parseTime(startField.getText()), e = parseTime(endField.getText()), fps = clip.movie.fps;
		if (s < 0 || e < 0) {
			Toolkit.getDefaultToolkit().beep();
			syncFields();
			return;
		}
		int from = (int)Math.min(clip.movie.length, Math.round(s*fps)), to = (int)Math.min(clip.movie.length, Math.round(e*fps));
		boolean moved = to != clip.end && from == clip.start;
		select(from, to <= from ? clip.movie.length : to, moved ? to - 1 : from);
	}

	private int here() {
		return headClip == clip && head >= 0 ? head : shown;
	}

	private void mark(boolean start) {
		int at = here(), last = Math.min(clip.movie.length, at + 1);
		int from = start ? at : at < clip.start || !clip.hasSelection() && at == clip.start ? 0 : clip.start;
		select(from, start ? clip.end > at ? clip.end : clip.movie.length : last, at);
	}

	/** Sposta il punto scelto di qualche fotogramma, lasciando la selezione se c'è. */
	private void move(int frames) {
		int at = clamp(here() + frames, 0, clip.movie.length - 1);
		stop();
		select(clip.hasSelection() ? clip.start : at, clip.hasSelection() ? clip.end : at, at);
		line.follow(at);
	}

	private double speed() {
		return ((Number)speedSpinner.getValue()).doubleValue();
	}

	private void setSpeed(double v) {
		syncing = true;
		double limited = Math.max(0.1, Math.min(10, v));
		speedSpinner.setValue(limited);
		speedSlider.setValue((int)Math.round(Math.log(limited)/Math.log(2)*100));
		syncing = false;
		if (clip != null) {
			syncFields();
		}
	}

	// ---------- Riproduzione ----------

	private void tick() {
		if (player.isPlaying() && headClip == clip && clip != null) {
			head = Math.min(player.position, clip.movie.length - 1);
			clockLabel.setText(time(head/clip.movie.fps));
			line.follow(head);
			line.repaint();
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
			head = preview ? -1 : Math.min(player.position, clip.movie.length - 1);
			shown = preview ? shown : head;
			label(preview ? "Guarda" : "Riprendi");
			showStill();
			return;
		}
		int end = clip.to(), loopStart = clip.from();
		int from = paused && head >= 0 && head < end - 1 ? head : clip.hasSelection() ? clip.start : shown < end - 1 ? shown : 0;
		startPlayer(clip.movie, from, loopStart, end, clip);
	}

	private void label(String text) {
		playButton.setText(text);
		playButton.setIcon(Glyph.of(text));
	}

	private void startPlayer(Movie m, int from, int loopStart, int end, Clip owner) {
		Dimension d = screen.size(m);
		stills.forget();
		player.play(m, from, loopStart, end, d.width, d.height, im -> SwingUtilities.invokeLater(() -> {
			if (player.isPlaying()) {
				screen.show(im);
			}
		}), this::stop);
		headClip = owner;
		paused = false;
		label("Pausa");
	}

	private void stop() {
		player.stop();
		paused = false;
		head = -1;
		headClip = null;
		label("Guarda");
		if (clip != null) {
			clockLabel.setText(time(shown/clip.movie.fps));
			showStill();
		}
		line.repaint();
	}

	private void stopPlaying() {
		shown = clip.start;
		stop();
	}

	private void previewSpeed() {
		stop();
		int from = clip.from();
		Movie m = clip.movie.speed(from, clip.to(), speed(), keepPitch.isSelected());
		startPlayer(m, from, from, clip.to() + m.length - clip.movie.length, null);
	}

	// ---------- Modifiche ----------

	/** Mette in uso un nuovo montaggio per la scheda corrente, ricordando il precedente per "Annulla". */
	private void change(Movie m, int start, int end) {
		if (m == null || m == clip.movie) {
			return;
		}
		if (m.length == 0) {
			error("Così non resterebbe niente del video.");
			return;
		}
		stop();
		clip.undo.push(new State(clip.movie, clip.start, clip.end));
		clip.redo.clear();
		clip.movie = m;
		clip.start = start;
		clip.end = end;
		clip.dirty = true;
		shown = clamp(end > start && (shown < start || shown >= end) ? start : shown, 0, m.length - 1);
		refresh();
	}

	/** Una modifica che non cambia la durata: la selezione resta dov'è. */
	private void effect(Movie m) {
		change(m, clip.start, clip.end);
	}

	/** Cambia un'impostazione dei pezzi nel tratto selezionato, oppure in tutto il video. */
	private void pieces(Consumer<Piece> f) {
		effect(clip.movie.map(clip.from(), clip.to(), (p, _) -> f.accept(p)));
	}

	private boolean photo() {
		return clip.movie.cut(clip.from(), clip.to()).stream().allMatch(p -> p.media != null && p.media.picture);
	}

	/** Una foto non ha una velocità: si allunga o si accorcia e basta. */
	private void stretchPhoto(double seconds) {
		int from = clip.from(), to = clip.to();
		Movie m = clip.movie.speed(from, to, (to - from)/clip.movie.fps/seconds, true);
		change(m, clip.start, clip.hasSelection() ? to + m.length - clip.movie.length : clip.start);
		setSpeed(1);
	}

	private void applySpeed() {
		if (speed() == 1) {
			message("La velocità è già 1×: sposta il cursore o scrivi la durata che vuoi ottenere.");
			return;
		}
		int from = clip.from(), to = clip.to();
		boolean sel = clip.hasSelection();
		Movie m = clip.movie.speed(from, to, speed(), keepPitch.isSelected());
		int at = sel ? from : (int)Math.round((double)clip.start/clip.movie.length*m.length);
		change(m, at, sel ? to + m.length - clip.movie.length : at);
		setSpeed(1);
	}

	private void keepRange() {
		int from = clip.start;
		shown = Math.max(0, here() - from);
		change(clip.movie.slice(from, clip.end), 0, 0);
	}

	private void deleteRange() {
		int from = clip.start;
		Movie none = new Movie(List.of(), List.of(), clip.movie.w, clip.movie.h, clip.movie.fps);
		shown = from;
		change(clip.movie.replace(from, clip.end, none), from, from);
	}

	private void extractRange() {
		addClip(new Clip(clip.name + " (tratto)", clip.source, clip.movie.slice(clip.start, clip.end), true));
	}

	private void splitClip() {
		int at = here();
		if (at <= 0 || at >= clip.movie.length) {
			message("Fai prima clic sulla striscia, nel punto in cui vuoi dividere il video.");
			return;
		}
		Clip c = clip;
		addClip(new Clip(c.name + " (parte 1)", c.source, c.movie.slice(0, at), true));
		addClip(new Clip(c.name + " (parte 2)", c.source, c.movie.slice(at, c.movie.length), true));
	}

	private void copy() {
		clipboard = clip.movie.slice(clip.start, clip.end);
		refresh();
	}

	private void paste() {
		insert(clipboard);
	}

	private void insert(Movie piece) {
		int from = clip.hasSelection() ? clip.start : here(), to = clip.hasSelection() ? clip.end : from;
		Movie p = piece.conform(clip.movie.w, clip.movie.h, clip.movie.fps);
		change(clip.movie.replace(from, to, p), from, from + p.length);
	}

	private void freeze() {
		int at = here();
		number("Fermo immagine", "Per quanti secondi:", 2, 0.1, 600, 0.5, v -> {
			// il fotogramma si ripete perché la riproduzione è quasi ferma
			Movie one = clip.movie.slice(at, at + 1), still = one.map(0, 1, (p, _) -> {
				p.frames = Math.max(1, (int)Math.round(v*clip.movie.fps));
				p.speed = p.media != null && p.media.picture ? 1 : 1e-4;
				p.reversed = false;
				p.gain0 = p.gain1 = 0;
				p.mix0 = p.mix1 = (p.mix0 + p.mix1)/2;
				p.light0 = p.light1 = (p.light0 + p.light1)/2;
			});
			Movie bare = still.withExtras(List.of());
			change(clip.movie.replace(at, at, bare), at, at + bare.length);
		});
	}

	private void fade(boolean in) {
		number(in ? "Dissolvenza in entrata" : "Dissolvenza in uscita", "Durata in secondi:", 1, 0.1, 60, 0.5, v -> {
			int from = clip.from(), to = clip.to(), d = Math.min(to - from, Math.max(1, (int)Math.round(v*clip.movie.fps)));
			effect(clip.movie.fade(in ? from : to - d, in ? from + d : to, in));
		});
	}

	private void gain(double factor) {
		pieces(p -> {
			p.gain0 *= factor;
			p.gain1 *= factor;
		});
	}

	private void normalize() {
		stop();
		Movie part = clip.movie.slice(clip.from(), clip.to()).withExtras(List.of());
		Float top = work("Misuro il volume…", () -> MovieAudio.peak(part));
		if (top != null && top > 1e-5) {
			gain(0.97/top);
		} else if (top != null) {
			message("Qui non c'è nessun suono da alzare.");
		}
	}

	/** Gira tutto il quadro, oppure solo le immagini del tratto selezionato lasciando il quadro com'è. */
	private void turn(int quarters) {
		Movie m = clip.movie;
		for (int i = 0; i < quarters; i++) {
			m = clip.hasSelection() ? m.map(clip.start, clip.end, (p, _) -> {
				p.turn();
				p.fit(clip.movie.w, clip.movie.h, false);
			}) : m.turn();
		}
		effect(m);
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

	// ---------- Inquadratura e colori ----------

	private static final String[] SHAPES = {"Libera", "16:9 (televisione, YouTube)", "9:16 (telefono, storie)", "1:1 (quadrato)", "4:5 (Instagram)", "4:3", "3:2", "21:9 (cinema)"};
	private static final double[] RATIOS = {0, 16/9.0, 9/16.0, 1, 0.8, 4/3.0, 1.5, 21/9.0};

	private void crop() {
		stop();
		Movie m = clip.movie;
		Stage stage = new Stage(m.w, m.h, true, true);
		Dimension d = stage.getPreferredSize();
		JLabel info = new JLabel(" ");
		JComboBox<String> shape = new JComboBox<>(SHAPES);
		stage.onChange(() -> info.setText("Resta: " + even(stage.box[2]*m.w) + "×" + even(stage.box[3]*m.h)));
		stage.paintWith((g, _) -> {
			Area dark = new Area(new Rectangle(0, 0, d.width, d.height));
			dark.subtract(new Area(new Rectangle2D.Double(stage.box[0]*d.width, stage.box[1]*d.height, stage.box[2]*d.width, stage.box[3]*d.height)));
			g.setColor(new Color(0, 0, 0, 150));
			g.fill(dark);
		});
		stage.ratio(0);
		shape.addActionListener(_ -> stage.ratio(RATIOS[shape.getSelectedIndex()]));
		new Stills(stage::back).ask(m, here(), d.width, d.height);
		JPanel box = new JPanel(new BorderLayout(0, 10));
		box.add(new JLabel("Trascina il rettangolo e i suoi angoli. Vale per tutto il video."), BorderLayout.NORTH);
		box.add(centered(stage));
		box.add(row(new JLabel("Proporzioni"), shape, info), BorderLayout.SOUTH);
		if (ask(box, "Ritaglia", "Ritaglia")) {
			double[] b = stage.box;
			if (b[2] < 0.999 || b[3] < 0.999) {
				effect(m.crop(b[0], b[1], b[2], b[3], even(b[2]*m.w), even(b[3]*m.h)));
			}
		}
	}

	private static JPanel centered(JComponent c) {
		JPanel p = new JPanel(new GridBagLayout());
		p.add(c);
		return p;
	}

	private void shape() {
		stop();
		Movie m = clip.movie;
		JComboBox<String> shape = new JComboBox<>(Arrays.copyOfRange(SHAPES, 1, SHAPES.length));
		JRadioButton bars = new JRadioButton("Tutta l'immagine, con bande nere", true), fill = new JRadioButton("Riempi il quadro, tagliando i bordi");
		ButtonGroup group = new ButtonGroup();
		group.add(bars);
		group.add(fill);
		Stage stage = new Stage(360, 260, false, true);
		Dimension d = stage.getPreferredSize();
		BufferedImage[] now = new BufferedImage[1];
		stage.box[2] = stage.box[3] = 0;
		Supplier<Movie> made = () -> {
			double r = RATIOS[shape.getSelectedIndex() + 1];
			int side = Math.min(m.w, m.h);
			return m.frame(even(r >= 1 ? side*r : side), even(r >= 1 ? side : side/r), fill.isSelected());
		};
		stage.paintWith((g, _) -> {
			Movie t = made.get();
			double k = Math.min(d.width*0.94/t.w, d.height*0.94/t.h);
			int w = (int)(t.w*k), h = (int)(t.h*k), x = (d.width - w)/2, y = (d.height - h)/2;
			g.setColor(RAISED);
			g.fillRect(0, 0, d.width, d.height);
			g.setColor(Color.BLACK);
			g.fillRect(x, y, w, h);
			if (now[0] != null) {
				boolean wide = (double)m.w/m.h > (double)t.w/t.h == !fill.isSelected();
				double s = wide ? (double)w/m.w : (double)h/m.h;
				Shape old = g.getClip();
				g.clipRect(x, y, w, h);
				g.drawImage(now[0], (int)(d.width/2 - m.w*s/2), (int)(d.height/2 - m.h*s/2), (int)(m.w*s), (int)(m.h*s), null);
				g.setClip(old);
			}
		});
		ActionListener again = _ -> stage.repaint();
		shape.addActionListener(again);
		bars.addActionListener(again);
		fill.addActionListener(again);
		new Stills(im -> {
			now[0] = im;
			stage.repaint();
		}).ask(m, here(), even(480), even(480.0*m.h/m.w));
		JPanel south = new JPanel();
		south.setLayout(new BoxLayout(south, BoxLayout.Y_AXIS));
		south.add(row(new JLabel("Forma"), shape));
		south.add(row(bars));
		south.add(row(fill));
		JPanel box = new JPanel(new BorderLayout(0, 10));
		box.add(centered(stage));
		box.add(south, BorderLayout.SOUTH);
		if (ask(box, "Forma del quadro", "Applica")) {
			effect(made.get());
		}
	}

	private void colors() {
		stop();
		Movie m = clip.movie;
		int at = here(), from = clip.from(), to = clip.to(), look = clamp(at, from, to - 1);
		Piece now = m.pieces.get(m.pieceAt(look));
		String[] names = {"Luminosità", "Contrasto", "Colore", "Temperatura", "Nitidezza"};
		String[] ends = {"scuro / chiaro", "piatto / deciso", "grigio / vivace", "freddo / caldo", "sfocato / nitido"};
		int[] old = {now.bright, now.contrast, now.color, now.warm, now.sharp};
		JSlider[] sliders = new JSlider[5];
		Stage stage = new Stage(m.w, m.h, false, true);
		stage.box[2] = stage.box[3] = 0;
		Dimension d = stage.getPreferredSize();
		Stills still = new Stills(stage::back);
		Supplier<Movie> made = () -> {
			int[] v = Arrays.stream(sliders).mapToInt(JSlider::getValue).toArray();
			return m.map(from, to, (p, _) -> {
				p.bright = v[0];
				p.contrast = v[1];
				p.color = v[2];
				p.warm = v[3];
				p.sharp = v[4];
			});
		};
		JPanel grid = new JPanel(new GridBagLayout());
		GridBagConstraints c = new GridBagConstraints();
		c.insets = new Insets(2, 4, 2, 8);
		c.anchor = GridBagConstraints.WEST;
		for (int i = 0; i < 5; i++) {
			sliders[i] = new JSlider(-100, 100, old[i]);
			sliders[i].setPreferredSize(new Dimension(300, 26));
			c.gridy = i;
			grid.add(new JLabel(names[i]), c);
			grid.add(sliders[i], c);
			JLabel hint = new JLabel(ends[i]);
			hint.setForeground(MUTED);
			grid.add(hint, c);
		}
		ChangeListener moved = _ -> still.ask(made.get(), look, d.width, d.height);
		Arrays.stream(sliders).forEach(s -> s.addChangeListener(moved));
		still.ask(m, look, d.width, d.height);
		c.gridy = 5;
		c.gridwidth = 3;
		JPanel reset = row();
		button(reset, "Riporta a zero", null, null, () -> Arrays.stream(sliders).forEach(s -> s.setValue(0)));
		grid.add(reset, c);
		JPanel box = new JPanel(new BorderLayout(0, 10));
		box.add(new JLabel(clip.hasSelection() ? "Vale solo per il tratto selezionato." : "Vale per tutto il video."), BorderLayout.NORTH);
		box.add(centered(stage));
		box.add(grid, BorderLayout.SOUTH);
		if (ask(box, "Colori", "Applica")) {
			effect(made.get());
		}
	}

	private void saveFrame() {
		int at = here();
		Movie m = clip.movie;
		File target = chooseTarget("Salva il fotogramma", clip.name + " " + time(at/m.fps).replace(':', '.'), "png", "png|jpg|jpeg");
		if (target == null) {
			return;
		}
		stop();
		Boolean ok = work("Salvo il fotogramma…", () -> {
			String ext = target.getName().toLowerCase().endsWith("png") ? "png" : "jpg";
			if (!ImageIO.write(MovieVideo.still(m, at, m.w, m.h), ext, target)) {
				throw new IOException("Non riesco a salvare questa immagine.");
			}
			return true;
		});
		if (ok != null) {
			infoLabel.setText("Salvato: " + target.getPath());
		}
	}

	// ---------- Elementi aggiunti ----------

	private JPopupMenu extraMenu(Extra e) {
		JPopupMenu m = new JPopupMenu();
		Object[][] all = {
			{"Modifica…", (Runnable)() -> {
				Extra n = editExtra(e, false);
				if (n != null) {
					swapExtra(e, n);
				}
			}}, {"Seleziona questo tratto", (Runnable)() -> select(e.start, e.end, e.start)},
			{"Porta davanti agli altri", (Runnable)() -> swapExtra(e, e.with(_ -> {
			}))}, {"Togli", (Runnable)() -> swapExtra(e, null)}
		};
		for (Object[] a : all) {
			JMenuItem it = new JMenuItem((String)a[0]);
			it.addActionListener(_ -> ((Runnable)a[1]).run());
			m.add(it);
		}
		return m;
	}

	private void swapExtra(Extra old, Extra made) {
		List<Extra> l = new ArrayList<>(clip.movie.extras);
		l.remove(old);
		if (made != null) {
			l.add(made);
		}
		effect(clip.movie.withExtras(l));
	}

	private void clearExtras() {
		if (!clip.movie.extras.isEmpty()) {
			effect(clip.movie.withExtras(List.of()));
		}
	}

	private void insertExtra(Kind kind) {
		stop();
		Movie m = clip.movie;
		int from = clip.hasSelection() ? clip.start : shown, span = (int)Math.round(5*m.fps);
		int to = clip.hasSelection() ? clip.end : kind == Kind.TEXT || kind == Kind.BLUR ? Math.min(m.length, from + span) : m.length;
		Extra e = new Extra(kind, from, to);
		if (kind == Kind.TEXT) {
			e.text = "Scrivi qui";
			e.y = 0.86;
			e.h = 0.07;
			e.fade = 0.3;
		} else if (kind == Kind.VIDEO) {
			Clip c = chooseClip();
			if (c == null) {
				return;
			}
			e.movie = c.movie;
			e.end = clip.hasSelection() ? to : Math.min(m.length, from + (int)Math.round(c.movie.seconds()*m.fps));
			e.w = 0.32;
			e.h = e.w*m.w/m.h*c.movie.h/c.movie.w;
			e.x = 0.98 - e.w/2;
			e.y = 0.97 - e.h/2;
		} else if (kind != Kind.BLUR) {
			File[] files = chooseFiles(kind == Kind.IMAGE ? "Scegli un'immagine" : "Scegli un brano (anche l'audio di un video)", false);
			Media media = files.length == 0 ? null : work("Apro " + files[0].getName() + "…", () -> Media.open(files[0]));
			if (media == null) {
				return;
			}
			if (kind == Kind.IMAGE ? !media.picture : media.audio < 0) {
				error(kind == Kind.IMAGE ? "Questo file non è un'immagine." : "Questo file non contiene audio.");
				return;
			}
			e.media = media;
			if (kind == Kind.IMAGE) {
				double k = Math.min(0.3, 0.4*media.w/media.h*m.h/m.w);
				e.w = k;
				e.h = k*m.w/m.h*media.h/media.w;
				e.x = 0.97 - e.w/2;
				e.y = 0.05 + e.h/2;
			} else {
				e.end = clip.hasSelection() ? to : Math.min(m.length, from + (int)Math.ceil(media.seconds*m.fps));
				e.fade = 1;
				e.volume = -6;
			}
		}
		Extra made = editExtra(e, true);
		if (made != null) {
			swapExtra(null, made);
		}
	}

	private Clip chooseClip() {
		List<Clip> others = Collections.list(clips.elements());
		others.remove(clip);
		if (others.isEmpty()) {
			message("Apri prima il video da mettere nel riquadro, poi torna su questo e riprova.");
			return null;
		}
		JComboBox<Clip> box = new JComboBox<>(others.toArray(Clip[]::new));
		return ask(row(new JLabel("Video da mettere nel riquadro"), box), "Video nel video", "Avanti") ? (Clip)box.getSelectedItem() : null;
	}

	/** Finestra per creare o correggere un elemento; restituisce null se si rinuncia. */
	private Extra editExtra(Extra old, boolean fresh) {
		stop();
		Movie m = clip.movie;
		Kind kind = old.kind;
		boolean text = kind == Kind.TEXT, music = kind == Kind.SOUND, sound = music || kind == Kind.VIDEO && old.movie.hasSound();
		Extra e = old.with(_ -> {
		});
		JPanel fields = new JPanel();
		fields.setLayout(new BoxLayout(fields, BoxLayout.Y_AXIS));
		JTextArea words = new JTextArea(e.text, 3, 34);
		JComboBox<String> font = new JComboBox<>(GraphicsEnvironment.getLocalGraphicsEnvironment().getAvailableFontFamilyNames()), style = new JComboBox<>(Extra.STYLES);
		JSpinner size = new JSpinner(new SpinnerNumberModel(Math.max(1, Math.min(60, Math.round(e.h*1000)/10.0)), 1, 60, 0.5));
		JSpinner volume = new JSpinner(new SpinnerNumberModel(e.volume, -80, 40, 1)), fade = new JSpinner(new SpinnerNumberModel(e.fade, 0, 60, 0.1)), below = new JSpinner(new SpinnerNumberModel(0.0, -80, 40, 1));
		JCheckBox loop = new JCheckBox("Ricomincia da capo se finisce prima", e.loop);
		JTextField from = new JTextField(time(e.start/m.fps), 8), to = new JTextField(time(e.end/m.fps), 8), in = new JTextField(time(e.in), 8);
		JButton color = new JButton("Colore");
		Stage stage = music ? null : new Stage(m.w, m.h, !text, false);
		if (text) {
			font.setSelectedItem(Arrays.asList(GraphicsEnvironment.getLocalGraphicsEnvironment().getAvailableFontFamilyNames()).contains(e.font) ? e.font : fresh && has("Segoe UI") ? "Segoe UI" : Font.SANS_SERIF);
			e.font = (String)font.getSelectedItem();
			font.setPreferredSize(new Dimension(190, font.getPreferredSize().height));
			style.setSelectedIndex(e.style);
			color.setIcon(swatch(e.rgb));
			color.addActionListener(_ -> {
				Color c = JColorChooser.showDialog(fields, "Colore della scritta", new Color(e.rgb));
				if (c != null) {
					e.rgb = c.getRGB()&0xFFFFFF;
					color.setIcon(swatch(e.rgb));
					stage.repaint();
				}
			});
			JScrollPane pane = new JScrollPane(words);
			pane.setAlignmentX(LEFT_ALIGNMENT);
			fields.add(pane);
			fields.add(row(new JLabel("Carattere"), font, new JLabel("Altezza (%)"), size));
			fields.add(row(new JLabel("Stile"), style, color));
		}
		fields.add(row(new JLabel(music ? "Si sente da" : "Si vede da"), from, new JLabel("a"), to));
		if (music) {
			fields.add(row(new JLabel("Comincia dal punto"), in, new JLabel("del brano (dura " + time(e.media.seconds) + ")")));
		}
		if (sound) {
			fields.add(row(new JLabel(music ? "Volume del brano (dB)" : "Volume del riquadro (dB)"), volume));
		}
		if (music) {
			fields.add(row(new JLabel("Cambia l'audio del video, in quel tratto, di (dB)"), below, new JLabel("-80 lo toglie")));
			fields.add(row(loop));
		}
		if (kind != Kind.BLUR) {
			fields.add(row(new JLabel(music ? "Sfuma all'inizio e alla fine per (secondi)" : "Compare e sparisce sfumando per (secondi)"), fade));
		}
		JPanel box = new JPanel(new BorderLayout(0, 10));
		if (stage != null) {
			prepare(stage, e, m, old, words, font, style, size);
			box.add(new JLabel(text ? "Trascina la scritta dove vuoi." : "Trascina il riquadro per spostarlo e gli angoli per ridimensionarlo."), BorderLayout.NORTH);
			box.add(centered(stage));
		}
		box.add(fields, BorderLayout.SOUTH);
		if (!ask(box, kind.label, fresh ? "Aggiungi" : "Applica")) {
			return null;
		}
		commit(size, volume, fade, below);
		double a = parseTime(from.getText()), b = parseTime(to.getText()), c = parseTime(in.getText());
		e.start = a < 0 ? e.start : (int)Math.round(a*m.fps);
		e.end = b < 0 ? e.end : (int)Math.round(b*m.fps);
		e.volume = value(volume);
		e.fade = value(fade);
		e.loop = loop.isSelected();
		e.in = music && c >= 0 ? c : e.in;
		if (text && e.text.isBlank() || e.start >= Math.min(e.end, m.length) || music && e.in >= e.media.seconds) {
			error(text && e.text.isBlank() ? "La scritta è vuota." : "I tempi indicati non vanno bene: controlla l'inizio e la fine.");
			return null;
		}
		double g = value(below);
		if (music && g != 0) {
			// l'audio del video e la musica cambiano insieme: un solo passo per annullare
			Movie quiet = m.map(clamp(e.start, 0, m.length), clamp(e.end, 0, m.length), (p, _) -> {
				p.gain0 *= g <= -80 ? 0 : Math.pow(10, g/20);
				p.gain1 *= g <= -80 ? 0 : Math.pow(10, g/20);
			});
			List<Extra> l = new ArrayList<>(m.extras);
			l.remove(old);
			l.add(e);
			effect(quiet.withExtras(l));
			return null;
		}
		return e;
	}

	/** Collega il riquadro di prova ai campi: ciò che si vede lì è ciò che si otterrà. */
	private void prepare(Stage stage, Extra e, Movie m, Extra old, JTextArea words, JComboBox<String> font, JComboBox<String> style, JSpinner size) {
		Dimension d = stage.getPreferredSize();
		boolean text = e.kind == Kind.TEXT;
		BufferedImage[] top = new BufferedImage[1];
		Runnable fit = () -> {
			e.text = words.getText();
			e.font = (String)font.getSelectedItem();
			e.style = style.getSelectedIndex();
			e.h = value(size)/100;
			BufferedImage im = Art.text(e, d.height);
			stage.box[2] = (double)im.getWidth()/d.width;
			stage.box[3] = (double)im.getHeight()/d.height;
			stage.box[0] = e.x - stage.box[2]/2;
			stage.box[1] = e.y - stage.box[3]/2;
			stage.repaint();
		};
		if (text) {
			fit.run();
			words.getDocument().addDocumentListener(new javax.swing.event.DocumentListener() {
				@Override
				public void insertUpdate(javax.swing.event.DocumentEvent ev) {
					fit.run();
				}

				@Override
				public void removeUpdate(javax.swing.event.DocumentEvent ev) {
					fit.run();
				}

				@Override
				public void changedUpdate(javax.swing.event.DocumentEvent ev) {
					fit.run();
				}
			});
			font.addActionListener(_ -> fit.run());
			style.addActionListener(_ -> fit.run());
			size.addChangeListener(_ -> fit.run());
			SwingUtilities.invokeLater(() -> {
				words.requestFocusInWindow();
				words.selectAll();
			});
		} else {
			double[] b = {e.x - e.w/2, e.y - e.h/2, e.w, e.h};
			System.arraycopy(b, 0, stage.box, 0, 4);
			if (e.kind != Kind.BLUR) {
				stage.ratio(e.w*m.w/(e.h*m.h));
			}
		}
		stage.onChange(() -> {
			e.x = stage.box[0] + stage.box[2]/2;
			e.y = stage.box[1] + stage.box[3]/2;
			e.w = text ? e.w : stage.box[2];
			e.h = text ? e.h : stage.box[3];
		});
		if (e.kind == Kind.VIDEO) {
			new Stills(im -> {
				top[0] = im;
				stage.repaint();
			}).ask(e.movie, (int)(e.in*e.movie.fps), even(400), even(400.0*e.movie.h/e.movie.w));
		} else if (e.kind == Kind.IMAGE) {
			try {
				top[0] = ImageIO.read(e.media.still());
			} catch (IOException ex) {
				// si vede solo la cornice
			}
		}
		stage.paintWith((g, _) -> {
			if (text) {
				Art.draw(g, Art.text(e, d.height), e, d.width, d.height, 1);
			} else if (e.kind == Kind.BLUR && stage.back() != null) {
				Art.blur(g, stage.back(), e, d.width, d.height);
			} else if (top[0] != null) {
				g.drawImage(top[0], (int)(stage.box[0]*d.width), (int)(stage.box[1]*d.height), (int)(stage.box[2]*d.width), (int)(stage.box[3]*d.height), null);
			}
		});
		List<Extra> others = new ArrayList<>(m.extras);
		others.remove(old);
		new Stills(stage::back).ask(m.withExtras(others), clamp(shown, e.start, Math.max(e.start, e.end - 1)), d.width, d.height);
	}

	private static boolean has(String font) {
		return Arrays.asList(GraphicsEnvironment.getLocalGraphicsEnvironment().getAvailableFontFamilyNames()).contains(font);
	}

	private static Icon swatch(int rgb) {
		BufferedImage im = new BufferedImage(16, 16, BufferedImage.TYPE_INT_ARGB);
		Graphics2D g = im.createGraphics();
		g.setColor(new Color(rgb));
		g.fillRect(0, 0, 16, 16);
		g.setColor(MUTED);
		g.drawRect(0, 0, 15, 15);
		g.dispose();
		return new ImageIcon(im);
	}

	private static double value(JSpinner s) {
		return ((Number)s.getValue()).doubleValue();
	}

	private static void commit(JSpinner... all) {
		for (JSpinner s : all) {
			try {
				s.commitEdit();
			} catch (java.text.ParseException e) {
				// testo non valido: resta l'ultimo valore corretto
			}
		}
	}

	private void insertSubtitles() {
		File[] files = chooseFiles("Scegli i sottotitoli (.srt)", false);
		if (files.length > 0) {
			importSubtitles(files[0]);
		}
	}

	void importSubtitles(File f) {
		stop();
		Movie m = clip.movie;
		List<Extra> l = new ArrayList<>(m.extras);
		try {
			l.addAll(subtitles(f, m.fps));
		} catch (IOException e) {
			error("Non riesco a leggere \"" + f.getName() + "\".");
			return;
		}
		int found = l.size() - m.extras.size();
		if (found == 0) {
			error("In \"" + f.getName() + "\" non trovo sottotitoli in formato SRT.");
			return;
		}
		effect(m.withExtras(l));
		message("Sottotitoli aggiunti: " + found + ".\nSe sono in anticipo o in ritardo, annulla e correggi prima il file .srt.");
	}

	static List<Extra> subtitles(File f, double fps) throws IOException {
		byte[] raw = Files.readAllBytes(f.toPath());
		String s;
		try {
			s = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(raw)).toString();
		} catch (CharacterCodingException e) {
			s = new String(raw, Charset.forName("windows-1252"));
		}
		List<Extra> out = new ArrayList<>();
		for (String block : s.replace("\uFEFF", "").replace("\r", "").split("\n\\s*\n")) {
			Matcher t = Pattern.compile("([\\d:]+[,.]\\d+)\\s*-->\\s*([\\d:]+[,.]\\d+)[^\n]*\n([\\s\\S]*)").matcher(block);
			if (t.find()) {
				Extra e = new Extra(Kind.TEXT, (int)Math.round(parseTime(t.group(1))*fps), (int)Math.round(parseTime(t.group(2))*fps));
				e.text = t.group(3).replaceAll("<[^>]*>|\\{[^}]*\\}", "").trim();
				e.font = has("Segoe UI") ? "Segoe UI" : Font.SANS_SERIF;
				e.h = 0.055;
				e.y = e.text.contains("\n") ? 0.88 : 0.91;
				if (!e.text.isBlank() && e.start >= 0 && e.end > e.start) {
					out.add(e);
				}
			}
		}
		return out;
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
		if (unsaved == 0 || confirm((unsaved == 1 ? "Un video ha" : unsaved + " video hanno") + " modifiche non salvate. Esco lo stesso?")) {
			player.stop();
			dispose();
			System.exit(0);
		}
	}

	private File[] chooseFiles(String title, boolean many) {
		FileDialog d = new FileDialog(this, title, FileDialog.LOAD);
		d.setMultipleMode(many);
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
		Tool.PREFS.put("folder", folder.getPath());
	}

	/** Chiede dove salvare; se manca l'estensione la aggiunge. Restituisce null se si rinuncia. */
	private File chooseTarget(String title, String name, String ext, String allowed) {
		FileDialog d = new FileDialog(this, title, FileDialog.SAVE);
		d.setDirectory(lastFolder.getPath());
		d.setFile(name.replaceAll("[\\\\/:*?\"<>|]", "_") + "." + ext);
		d.setVisible(true);
		if (d.getFile() == null) {
			return null;
		}
		File typed = new File(d.getDirectory(), d.getFile());
		boolean complete = typed.getName().toLowerCase().matches(".*\\.(" + allowed + ")");
		File target = complete ? typed : new File(typed.getPath() + "." + ext);
		if (inUse(target)) {
			error("\"" + target.getName() + "\" è uno dei file da cui sto prendendo le immagini o i suoni.\nScegli un altro nome: così l'originale resta intatto.");
			return null;
		}
		// se ho aggiunto io l'estensione, il sistema non ha potuto chiedere conferma
		if (!complete && target.exists() && !confirm("\"" + target.getName() + "\" esiste già. Lo sostituisco?")) {
			return null;
		}
		rememberFolder(target.getParentFile());
		return target;
	}

	private boolean inUse(File f) {
		return Collections.list(clips.elements()).stream().anyMatch(c -> c.uses(f)) || clipboard != null && new Clip("", null, clipboard, false).uses(f);
	}

	private void open() {
		openFiles(Arrays.asList(chooseFiles("Apri video", true)));
	}

	void openFiles(List<File> files) {
		if (!files.isEmpty() && Tool.ffmpeg == null) {
			askFfmpeg("Per aprire i video serve FFmpeg.");
		}
		for (File f : files) {
			String name = f.getName().toLowerCase();
			if (name.endsWith(".montaggio")) {
				loadProject(f);
				continue;
			}
			if (name.endsWith(".srt") && clip != null) {
				importSubtitles(f);
				continue;
			}
			Media m = work("Apro " + f.getName() + "…", () -> Media.open(f));
			if (m != null && m.video < 0) {
				message("\"" + f.getName() + "\" contiene solo audio.\nPer aggiungerlo a un video usa Inserisci > Musica o altro audio.");
			} else if (m != null) {
				addClip(new Clip(baseName(f), f, Movie.of(m), false));
			} else if (Job.cancelled || Tool.ffmpeg == null) {
				break;
			}
		}
	}

	static String baseName(File f) {
		return f.getName().replaceFirst("\\.[^.]+$", "");
	}

	private void export(boolean onlySelection, boolean onlySound) {
		stop();
		Movie m = onlySelection ? clip.movie.slice(clip.start, clip.end) : clip.movie;
		if (onlySound && !m.hasSound()) {
			message("Questo video non ha audio.");
			return;
		}
		FormatPanel panel = new FormatPanel(onlySound ? Format.SOUNDS : Format.VIDEOS, onlySound ? lastSound : lastVideo, m);
		String what = (onlySound ? "Salvo l'audio " : "Salvo ") + (onlySelection ? "del solo tratto selezionato (" : onlySound ? "di tutto il video (" : "tutto il video (") + time(m.seconds()) + ").";
		JPanel box = new JPanel(new BorderLayout(0, 10));
		box.add(new JLabel(onlySound ? what : what.replace("del solo", "solo il")), BorderLayout.NORTH);
		box.add(panel);
		if (!ask(box, onlySound ? "Salva solo l'audio" : "Salva con nome", "Scegli dove…")) {
			return;
		}
		Options o = panel.read();
		if (onlySound) {
			lastSound = o;
		} else {
			lastVideo = o;
		}
		File target = chooseTarget("Salva con nome", clip.name, o.format.ext, o.format.ext);
		if (target != null) {
			exportTo(m, target, o, !onlySelection && !onlySound);
		}
	}

	void exportTo(Movie m, File target, Options o, boolean whole) {
		Clip c = clip;
		long begin = System.nanoTime();
		Boolean ok = work("Salvo " + target.getName() + "…", () -> {
			Export.save(m, target, o, c.source);
			return true;
		});
		if (ok != null) {
			c.dirty = c.dirty && !whole;
			refresh();
			infoLabel.setText("Salvato: " + target.getPath() + "   |   " + weight(target.length()) + "   |   in " + time((System.nanoTime() - begin)/1e9).replaceAll("\\.\\d+$", ""));
		}
	}

	static String weight(long bytes) {
		return bytes < 1000000 ? Math.max(1, bytes/1000) + " KB" : String.format(bytes < 10000000 ? "%.1f MB" : "%.0f MB", bytes/1e6);
	}

	private void exportCopy() {
		stop();
		Movie m = clip.hasSelection() ? clip.movie.slice(clip.start, clip.end) : clip.movie;
		Piece p = m.untouched();
		if (p == null) {
			message("Questo salvataggio copia i dati così come sono, quindi va bene solo per un tratto unico\nsenza altre modifiche. Per questo video usa \"Salva con nome\".");
			return;
		}
		String name = p.media.file.getName(), ext = name.contains(".") ? name.substring(name.lastIndexOf('.') + 1).toLowerCase() : "mkv";
		File target = chooseTarget("Salva senza ricodificare", clip.name + (m.length < clip.movie.length ? " (tratto)" : " (copia)"), ext, "mp4|mkv|mov|m4v|webm|avi|ts|mpg|mpeg|flv|wmv|3gp|" + Pattern.quote(ext));
		if (target != null) {
			Boolean ok = work("Copio il video…", () -> {
				Export.copy(p, m.fps, target);
				return true;
			});
			if (ok != null) {
				clip.dirty = clip.dirty && clip.hasSelection();
				refresh();
				infoLabel.setText("Salvato: " + target.getPath() + "   |   " + weight(target.length()));
			}
		}
	}

	/** Un progetto contiene solo le istruzioni di montaggio: i video restano dove sono. */
	private void saveProject() {
		File target = chooseTarget("Salva progetto", clip.name, "montaggio", "montaggio");
		if (target == null) {
			return;
		}
		try {
			writeProject(target, Collections.list(clips.elements()));
			clips.elements().asIterator().forEachRemaining(c -> c.dirty = false);
			refresh();
			infoLabel.setText("Progetto salvato: " + target.getPath() + "   |   non spostare i video originali");
		} catch (IOException e) {
			error("Non riesco a salvare il progetto.\n" + e.getMessage());
		}
	}

	static void writeProject(File target, List<Clip> all) throws IOException {
		File temp = File.createTempFile("progetto", ".tmp", target.getAbsoluteFile().getParentFile());
		try {
			try (ObjectOutputStream out = new ObjectOutputStream(new BufferedOutputStream(new FileOutputStream(temp)))) {
				out.writeInt(all.size());
				for (Clip c : all) {
					out.writeObject(c.name);
					out.writeObject(c.source);
					out.writeObject(c.movie);
				}
			}
			Files.move(temp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING);
		} finally {
			temp.delete();
		}
	}

	static List<Clip> readProject(File f) throws IOException, ClassNotFoundException {
		List<Clip> out = new ArrayList<>();
		try (ObjectInputStream in = new ObjectInputStream(new BufferedInputStream(new FileInputStream(f)))) {
			// da un file si accettano solo le classi del montaggio, mai altro
			in.setObjectInputFilter(ObjectInputFilter.Config.createFilter(VideoEditor.class.getName() + "$*;java.util.ArrayList;java.io.File;java.lang.*;!*"));
			for (int n = in.readInt(); n > 0; n--) {
				out.add(new Clip((String)in.readObject(), (File)in.readObject(), (Movie)in.readObject(), false));
			}
		}
		return out;
	}

	private void openProject() {
		File[] files = chooseFiles("Apri progetto (.montaggio)", false);
		if (files.length > 0) {
			loadProject(files[0]);
		}
	}

	private void loadProject(File f) {
		try {
			Set<String> missing = new TreeSet<>();
			for (Clip c : readProject(f)) {
				c.movie.sources().stream().filter(m -> !m.file.isFile()).forEach(m -> missing.add(m.file.getPath()));
				addClip(c);
			}
			if (!missing.isEmpty()) {
				error("Non trovo questi file usati dal progetto:\n" + String.join("\n", missing) + "\n\nRimettili dov'erano, poi riapri il progetto.");
			}
		} catch (IOException | ClassNotFoundException | RuntimeException e) {
			error("\"" + f.getName() + "\" non è un progetto leggibile da questa versione del programma.");
		}
	}

	/** Scelta di formato, qualità, dimensioni e fotogrammi, usata sia per salvare sia per convertire. */
	static final class FormatPanel extends JPanel {
		private static final long serialVersionUID = 5647382910564738291L;
		private static final Integer[] SIDES = {0, 2160, 1440, 1080, 720, 480, 360, 240};
		private static final Double[] RATES = {0.0, 10.0, 15.0, 24.0, 25.0, 30.0, 50.0, 60.0};
		private static String encoders;
		private final JComboBox<Format> format = new JComboBox<>();
		private final JComboBox<String> quality = new JComboBox<>(new String[] {"Alta", "Buona", "Leggera", "Scelgo quanto deve pesare"}), side = new JComboBox<>(), rate = new JComboBox<>();
		private final JSpinner size = new JSpinner(new SpinnerNumberModel(25, 1, 100000, 1));

		/** m serve a mostrare le misure dell'originale; null se i file sono più d'uno. */
		FormatPanel(Format[] formats, Options o, Movie m) {
			super(new GridLayout(0, 2, 8, 8));
			for (Format f : formats) {
				if (writes(f.video) && writes(f.audio)) {
					format.addItem(f);
				}
			}
			for (int s : SIDES) {
				side.addItem(s == 0 ? "Come l'originale" + (m == null ? "" : " (" + m.w + "×" + m.h + ")") : m == null ? "Lato corto " + s : even((double)m.w*s/Math.min(m.w, m.h)) + "×" + even((double)m.h*s/Math.min(m.w, m.h)));
			}
			for (double r : RATES) {
				rate.addItem(r == 0 ? "Come l'originale" + (m == null ? "" : " (" + String.format("%.2f", m.fps).replaceAll("[.,]00$", "") + ")") : String.valueOf((int)r));
			}
			format.setMaximumRowCount(20);
			format.setSelectedItem(Arrays.asList(formats).contains(o.format) ? o.format : formats[0]);
			quality.setSelectedIndex(o.quality);
			size.setValue(o.megabytes);
			side.setSelectedIndex(Math.max(0, Arrays.asList(SIDES).indexOf(o.side)));
			rate.setSelectedIndex(Math.max(0, Arrays.asList(RATES).indexOf(o.fps)));
			ActionListener sync = _ -> sync();
			format.addActionListener(sync);
			quality.addActionListener(sync);
			String[] names = {"Formato", "Qualità", "Peso massimo (MB)", "Dimensioni", "Fotogrammi al secondo"};
			JComponent[] boxes = {format, quality, size, side, rate};
			for (int i = 0; i < names.length; i++) {
				if (formats != Format.SOUNDS || i < 2) {
					add(new JLabel(names[i]));
					add(boxes[i]);
				}
			}
			if (formats == Format.SOUNDS) {
				quality.removeItemAt(3);
			}
			sync();
		}

		private static boolean writes(String codec) {
			if (encoders == null) {
				try {
					encoders = Tool.run(Tool.need(), "-hide_banner", "-encoders");
				} catch (IOException e) {
					return true;
				}
			}
			return codec == null || encoders.contains(" " + codec + " ");
		}

		private void sync() {
			Format f = (Format)format.getSelectedItem();
			boolean video = f.video != null;
			quality.setEnabled(!"gif".equals(f.video));
			size.setEnabled(video && f.sizable() && quality.getSelectedIndex() == 3);
			side.setEnabled(video);
			rate.setEnabled(video);
		}

		Options read() {
			commit(size);
			Options o = new Options();
			o.format = (Format)format.getSelectedItem();
			o.quality = quality.getSelectedIndex() == 3 && (o.format.video == null || !o.format.sizable()) ? 1 : quality.getSelectedIndex();
			o.megabytes = (int)value(size);
			o.side = SIDES[side.getSelectedIndex()];
			o.fps = RATES[rate.getSelectedIndex()];
			return o;
		}
	}

	private void convert() {
		stop();
		File[] files = chooseFiles("Scegli i file da convertire", true);
		if (files.length == 0) {
			return;
		}
		if (Tool.ffmpeg == null) {
			askFfmpeg("Per convertire i video serve FFmpeg.");
			return;
		}
		FormatPanel panel = new FormatPanel(Stream.concat(Arrays.stream(Format.VIDEOS), Arrays.stream(Format.SOUNDS)).toArray(Format[]::new), lastVideo, null);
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
			Options o = panel.read();
			lastVideo = o.format.video == null ? lastVideo : o;
			convertFiles(files, new File(folder.getText()), o);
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
					Export.save(Movie.of(Media.open(f)), target, o, f);
					done[0]++;
				} catch (NoFfmpeg e) {
					throw e;
				} catch (IOException | IllegalArgumentException e) {
					Job.check();
					failed.add(f.getName() + ": " + String.valueOf(e.getMessage()).split("\n")[0]);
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
		double volume;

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
		AbstractTableModel model = new AbstractTableModel() {
			private static final long serialVersionUID = 6758493021675849302L;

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
				return new String[] {"N.", "Video", "Durata", "Dimensioni", "Volume (dB)"}[c];
			}

			@Override
			public boolean isCellEditable(int r, int c) {
				return c == 4;
			}

			@Override
			public Object getValueAt(int r, int c) {
				Part p = parts.get(r);
				return c == 0 ? r + 1 : c == 1 ? p.clip.name : c == 2 ? time(p.clip.movie.seconds()) : c == 3 ? p.clip.movie.w + "×" + p.clip.movie.h : String.valueOf(p.volume);
			}

			@Override
			public void setValueAt(Object v, int r, int c) {
				try {
					parts.get(r).volume = Math.max(-80, Math.min(40, Double.parseDouble(v.toString().trim().replace(',', '.'))));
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
		button(tools, "Duplica", "Aggiunge ancora lo stesso video", null, () -> {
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
		JRadioButton after = new JRadioButton("Uno dopo l'altro", true), together = new JRadioButton("Affiancati (si vedono e si sentono insieme)");
		ButtonGroup group = new ButtonGroup();
		group.add(after);
		group.add(together);
		JComboBox<String> between = new JComboBox<>(new String[] {"Stacco netto", "Dissolvenza incrociata di", "Passaggio dal nero di"});
		JSpinner seconds = new JSpinner(new SpinnerNumberModel(1.0, 0.1, 30.0, 0.5));
		seconds.setPreferredSize(new Dimension(80, seconds.getPreferredSize().height));
		ActionListener mode = _ -> {
			between.setEnabled(after.isSelected());
			seconds.setEnabled(after.isSelected() && between.getSelectedIndex() > 0);
		};
		after.addActionListener(mode);
		together.addActionListener(mode);
		between.addActionListener(mode);
		mode.actionPerformed(null);
		JPanel south = new JPanel();
		south.setLayout(new BoxLayout(south, BoxLayout.Y_AXIS));
		south.add(row(after, between, seconds, new JLabel("secondi")));
		south.add(row(together));
		JScrollPane pane = new JScrollPane(table);
		pane.setPreferredSize(new Dimension(560, 220));
		JPanel side = new JPanel(new BorderLayout());
		side.add(tools, BorderLayout.NORTH);
		JPanel box = new JPanel(new BorderLayout(8, 8));
		box.add(pane);
		box.add(side, BorderLayout.EAST);
		box.add(south, BorderLayout.SOUTH);
		if (!ask(box, "Unisci video", "Crea il nuovo video")) {
			return;
		}
		if (table.isEditing()) {
			table.getCellEditor().stopCellEditing();
		}
		commit(seconds);
		if (parts.size() < 2) {
			message("Servono almeno due video: aprine un altro, oppure usa \"Duplica\" per mettere due volte lo stesso.");
			return;
		}
		int kind = between.getSelectedIndex();
		mergeParts(parts, together.isSelected(), kind == 0 ? 0 : value(seconds), kind == 2);
	}

	void mergeParts(List<Part> parts, boolean together, double cross, boolean dark) {
		List<Movie> all = new ArrayList<>();
		for (Part p : parts) {
			Movie m = p.clip.movie;
			double g = p.volume <= -80 ? 0 : Math.pow(10, p.volume/20);
			all.add(p.volume == 0 ? m : m.map(0, m.length, (q, _) -> {
				q.gain0 *= g;
				q.gain1 *= g;
			}));
		}
		addClip(new Clip("Unione", null, together ? Movie.grid(all) : Movie.join(all, cross, dark), true));
	}

	// ---------- Registrazione ----------

	/** Le sorgenti video del computer: nome da mostrare e argomenti per FFmpeg. */
	static Map<String, List<String>> cameras() {
		Map<String, List<String>> out = new LinkedHashMap<>();
		String os = System.getProperty("os.name");
		try {
			if (os.startsWith("Windows")) {
				out.put("Schermo", List.of("-f", "gdigrab", "-framerate", "30", "-i", "desktop"));
				Matcher t = Pattern.compile("\"([^\"]+)\"\\s*\\((?:video|none)\\)").matcher(Tool.run(Tool.need(), "-hide_banner", "-list_devices", "true", "-f", "dshow", "-i", "dummy"));
				while (t.find()) {
					out.put(t.group(1), List.of("-f", "dshow", "-rtbufsize", "256M", "-i", "video=" + t.group(1)));
				}
			} else if (os.startsWith("Mac")) {
				String text = Tool.run(Tool.need(), "-hide_banner", "-f", "avfoundation", "-list_devices", "true", "-i", "").split("AVFoundation audio")[0];
				Matcher t = Pattern.compile("\\[(\\d+)] (.+)").matcher(text);
				while (t.find()) {
					boolean whole = t.group(2).startsWith("Capture screen");
					out.put(t.group(2).replace("Capture screen", "Schermo"), whole ? List.of("-f", "avfoundation", "-capture_cursor", "1", "-framerate", "30", "-i", t.group(1) + ":none") : List.of("-f", "avfoundation", "-framerate", "30", "-i", t.group(1) + ":none"));
				}
			} else {
				if (System.getenv("DISPLAY") != null) {
					out.put("Schermo", List.of("-f", "x11grab", "-framerate", "30", "-i", System.getenv("DISPLAY")));
				}
				File[] all = new File("/dev").listFiles((_, n) -> n.matches("video\\d+"));
				for (File f : all == null ? new File[0] : all) {
					out.put("Webcam " + f.getName(), List.of("-f", "v4l2", "-i", f.getPath()));
				}
			}
		} catch (IOException e) {
			// nessun elenco: restano le sorgenti già trovate
		}
		return out;
	}

	private void record() {
		stop();
		if (Tool.ffmpeg == null) {
			askFfmpeg("Per registrare serve FFmpeg.");
			return;
		}
		Map<String, List<String>> sources = work("Cerco schermo e webcam…", VideoEditor::cameras);
		if (sources == null || sources.isEmpty()) {
			error("Non trovo né uno schermo né una webcam da registrare.");
			return;
		}
		File videos = new File(System.getProperty("user.home"), "Videos"), home = videos.isDirectory() ? videos : new File(System.getProperty("user.home"));
		JComboBox<String> from = new JComboBox<>(sources.keySet().toArray(String[]::new));
		JCheckBox voice = new JCheckBox("Registra anche il microfono", true);
		JTextField folder = new JTextField(home.getPath(), 28);
		JPanel box = new JPanel();
		box.setLayout(new BoxLayout(box, BoxLayout.Y_AXIS));
		box.add(row(new JLabel("Che cosa registrare"), from));
		box.add(row(voice));
		box.add(row(new JLabel("Cartella"), folder));
		if (!ask(box, "Registra", "Comincia")) {
			return;
		}
		File target = new File(folder.getText(), "Registrazione " + LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH.mm.ss")) + ".mkv");
		if (!target.getParentFile().isDirectory()) {
			error("Questa cartella non esiste:\n" + folder.getText());
			return;
		}
		String name = (String)from.getSelectedItem();
		capture(sources.get(name), name.startsWith("Schermo"), voice.isSelected(), target);
	}

	void capture(List<String> source, boolean wholeScreen, boolean voice, File target) {
		File picture = null, raw = null;
		Process p = null;
		TargetDataLine mic = null;
		boolean kept = false;
		try {
			picture = File.createTempFile("ripresa", ".mkv", target.getParentFile());
			raw = File.createTempFile("voce", ".raw");
			mic = voice ? microphone() : null;
			if (voice && mic == null && !confirm("Non trovo un microfono utilizzabile. Registro lo stesso, senza audio?")) {
				return;
			}
			List<String> cmd = new ArrayList<>(Arrays.asList(Tool.need(), "-y", "-v", "error"));
			cmd.addAll(source);
			cmd.addAll(Arrays.asList("-vf", "crop=trunc(iw/2)*2:trunc(ih/2)*2,format=yuv420p", "-c:v", "libx264", "-preset", "ultrafast", "-crf", "18", picture.getPath()));
			p = Tool.start(cmd, false);
			StringBuffer errors = new StringBuffer();
			Tool.drain(p.getInputStream(), new StringBuffer());
			Tool.drain(p.getErrorStream(), errors);
			boolean[] on = {true};
			int[] level = {0};
			Thread listener = mic == null ? null : listen(mic, raw, on, level);
			boolean keep = waitRecording(p, wholeScreen, mic != null, level);
			on[0] = false;
			if (p.isAlive()) {
				// "q" chiede a FFmpeg di chiudere il file per bene
				p.getOutputStream().write('q');
				p.getOutputStream().flush();
			}
			if (listener != null) {
				listener.join(2000);
			}
			if (!p.waitFor(15, TimeUnit.SECONDS)) {
				p.destroyForcibly();
			}
			if (!keep) {
				return;
			}
			File seen = picture, heard = mic == null ? null : raw;
			Media m = seen.length() == 0 ? null : work("Preparo la registrazione…", () -> {
				finish(seen, heard, target);
				return Media.open(target);
			});
			if (m != null) {
				kept = true;
				addClip(new Clip(baseName(target), target, Movie.of(m), false));
				infoLabel.setText("Registrazione conservata in " + target.getPath());
			} else if (seen.length() == 0) {
				error("La registrazione non è riuscita.\n" + Tool.shorten(errors));
			}
		} catch (IOException e) {
			error("La registrazione non è riuscita.\n" + e.getMessage());
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
		} finally {
			if (mic != null) {
				mic.close();
			}
			if (p != null) {
				p.destroyForcibly();
			}
			for (File f : Arrays.asList(picture, raw, kept ? null : target)) {
				if (f != null) {
					f.delete();
				}
			}
		}
	}

	private static TargetDataLine microphone() {
		try {
			AudioFormat f = new AudioFormat(44100, 16, 1, true, false);
			TargetDataLine mic = AudioSystem.getTargetDataLine(f);
			mic.open(f);
			return mic;
		} catch (LineUnavailableException | IllegalArgumentException | SecurityException e) {
			return null;
		}
	}

	private static Thread listen(TargetDataLine mic, File raw, boolean[] on, int[] level) {
		mic.start();
		return daemon("mic", () -> {
			byte[] buf = new byte[4410];
			try (OutputStream out = new BufferedOutputStream(new FileOutputStream(raw))) {
				while (on[0]) {
					int n = Math.max(0, mic.read(buf, 0, buf.length)), top = 0;
					for (int i = 0; i + 1 < n; i += 2) {
						top = Math.max(top, Math.abs(buf[i]&255|buf[i + 1]<<8));
					}
					level[0] = top;
					out.write(buf, 0, n);
				}
			} catch (IOException e) {
				// disco pieno: resta quello che è stato scritto
			}
		});
	}

	/** Il piccolo riquadro che resta visibile durante la ripresa. */
	private boolean waitRecording(Process p, boolean wholeScreen, boolean voice, int[] level) {
		JDialog d = new JDialog((Frame)null, "Registrazione", true);
		boolean[] keep = {false};
		JLabel clock = new JLabel("0:00", JLabel.CENTER);
		clock.setFont(new Font(Font.MONOSPACED, Font.BOLD, 26));
		clock.setForeground(HEAD);
		JProgressBar meter = new JProgressBar(0, 32768);
		meter.setVisible(voice);
		JPanel tools = new JPanel(new FlowLayout(FlowLayout.CENTER, 8, 0));
		accent(button(tools, "Termina e usa", null, null, () -> {
			keep[0] = true;
			d.dispose();
		}));
		button(tools, "Scarta", null, null, d::dispose);
		JPanel box = new JPanel(new BorderLayout(0, 10));
		box.setBorder(BorderFactory.createEmptyBorder(12, 16, 12, 16));
		box.add(clock, BorderLayout.NORTH);
		box.add(meter);
		box.add(tools, BorderLayout.SOUTH);
		d.setContentPane(box);
		d.setDefaultCloseOperation(DO_NOTHING_ON_CLOSE);
		d.setAlwaysOnTop(true);
		d.pack();
		Rectangle room = GraphicsEnvironment.getLocalGraphicsEnvironment().getMaximumWindowBounds();
		d.setLocation(room.x + room.width - d.getWidth() - 20, room.y + room.height - d.getHeight() - 20);
		long begin = System.nanoTime();
		Timer timer = new Timer(100, _ -> {
			clock.setText(time((System.nanoTime() - begin)/1e9).replaceAll("\\.\\d+$", ""));
			meter.setValue(level[0]);
			if (!p.isAlive()) {
				keep[0] = true;
				d.dispose();
			}
		});
		timer.start();
		if (wholeScreen) {
			setState(ICONIFIED);
		}
		d.setVisible(true);
		timer.stop();
		setState(NORMAL);
		toFront();
		return keep[0];
	}

	/** Mette insieme ripresa e voce. Finiscono nello stesso istante, quindi si toglie dall'inizio della voce ciò che avanza. */
	private static void finish(File picture, File raw, File target) throws IOException {
		if (raw == null || raw.length() < 1000) {
			Files.move(picture.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING);
			return;
		}
		double extra = raw.length()/88200.0 - Media.open(picture).seconds;
		String text = Tool.run(Tool.need(), "-y", "-nostdin", "-v", "error", "-i", picture.getPath(), "-ss", num(Math.max(0, extra)), "-f", "s16le", "-ar", "44100", "-ac", "1", "-i", raw.getPath(),
			"-map", "0:v", "-map", "1:a", "-c:v", "copy", "-c:a", "aac", "-b:a", "160k", target.getPath());
		if (target.length() == 0) {
			throw new IOException("Non riesco a unire immagini e voce.\n" + Tool.shorten(new StringBuffer(text)));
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
			if (c instanceof NoFfmpeg) {
				askFfmpeg(c.getMessage());
			} else if (c instanceof OutOfMemoryError) {
				error("Memoria insufficiente per questo video.\nProva con dimensioni più piccole, oppure avvia il programma con più memoria:\njava -Xmx6g VideoEditor.java");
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
			Job.cancelled = true;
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
		JOptionPane.showMessageDialog(this, text, "Editor video", JOptionPane.INFORMATION_MESSAGE);
	}

	private void error(String text) {
		JOptionPane.showMessageDialog(this, text, "Editor video", JOptionPane.ERROR_MESSAGE);
	}

	private void number(String title, String label, double value, double min, double max, double step, DoubleConsumer action) {
		stop();
		JSpinner s = new JSpinner(new SpinnerNumberModel(value, min, max, step));
		s.setPreferredSize(new Dimension(100, s.getPreferredSize().height));
		String where = title.startsWith("Fermo") ? "Va nel punto che stai guardando." : clip.hasSelection() ? "Agisce solo sul tratto selezionato." : "Agisce su tutto il video.";
		JPanel box = new JPanel(new BorderLayout(0, 8));
		box.add(row(new JLabel(label), s));
		box.add(new JLabel("  " + where), BorderLayout.SOUTH);
		if (ask(box, title, "Applica")) {
			commit(s);
			action.accept(value(s));
		}
	}

	private void askFfmpeg(String reason) {
		String now = Tool.ffmpeg == null ? "Ora non è stato trovato." : "Ora uso: " + Tool.ffmpeg;
		String text = reason + "\n" + now + "\n\nÈ un programma gratuito. Per installarlo, da un terminale:\n"
			+ "   Windows:  winget install ffmpeg\n   macOS:  brew install ffmpeg\n   Linux:  sudo apt install ffmpeg\n\n"
			+ "Poi premi \"Cerca di nuovo\", oppure indica tu il file ffmpeg.";
		Object[] options = {"Cerca di nuovo", "Scegli il file…", "Chiudi"};
		int r = JOptionPane.showOptionDialog(this, text, "FFmpeg", JOptionPane.DEFAULT_OPTION, JOptionPane.INFORMATION_MESSAGE, null, options, options[0]);
		if (r == 0) {
			Tool.ffmpeg = Tool.findFfmpeg();
			message(Tool.ffmpeg == null ? "Non l'ho trovato. Se lo hai appena installato, chiudi e riavvia il programma da un nuovo terminale." : "Trovato: " + Tool.ffmpeg);
		} else if (r == 1) {
			FileDialog d = new FileDialog(this, "Dov'è ffmpeg?", FileDialog.LOAD);
			d.setVisible(true);
			String path = d.getFile() == null ? null : new File(d.getDirectory(), d.getFile()).getPath();
			if (path != null && Tool.works(path)) {
				Tool.ffmpeg = path;
				Tool.PREFS.put("ffmpeg", path);
			} else if (path != null) {
				error("Questo file non è FFmpeg, oppure accanto manca ffprobe.");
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
			{"text", TEXT}, {"nimbusDisabledText", FAINT}, {"nimbusSelectedText", Color.WHITE}, {"nimbusSelectionBackground", new Color(0x2B6F72)},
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
			// Nimbus non farebbe mai il cursore più lungo di 1000 punti, anche quando si vede già tutto
			d.put("ScrollBar.maximumThumbSize", new Dimension(100000, 100000));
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
				} else if (part.endsWith("ScrollBarThumb") && w > 6 && h > 8) {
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
			VideoEditor editor = new VideoEditor();
			editor.setVisible(true);
			if (Tool.ffmpeg == null) {
				editor.askFfmpeg("Per lavorare con i video serve FFmpeg.");
			}
			editor.openFiles(Arrays.stream(args).map(File::new).toList());
		});
	}
}