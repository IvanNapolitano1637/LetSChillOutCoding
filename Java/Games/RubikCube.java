import java.awt.*;
import java.awt.event.*;
import java.awt.font.FontRenderContext;
import java.awt.font.LineBreakMeasurer;
import java.awt.font.TextAttribute;
import java.awt.font.TextLayout;
import java.awt.geom.*;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.URI;
import java.text.AttributedString;
import java.text.Normalizer;
import java.util.*;
import java.util.List;
import java.util.function.*;
import java.util.prefs.Preferences;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.IntStream;
import javax.swing.*;
import javax.swing.Timer;
import javax.swing.plaf.basic.BasicScrollBarUI;

/**
 * Cubo di Rubik 3D con guida alla soluzione, in dodici lingue: un solo file e nessuna libreria esterna.
 * Avvio: java RubikCube.java (Java 22 o successivo).
 */
public class RubikCube extends JFrame {

	private static final long serialVersionUID = 2719384650192837465L;

	// ==================== Vettori ====================

	static final Map<String, int[]> AXIS = new LinkedHashMap<>();
	static final Map<String, String> OPPOSITE = Map.of("U", "D", "D", "U", "R", "L", "L", "R", "F", "B", "B", "F");
	/** Gli strati di mezzo girano come la faccia a cui sono associati. */
	static final Map<String, String> SLICES = Map.of("M", "L", "E", "D", "S", "F");

	static {
		AXIS.put("U", new int[] {0, 1, 0});
		AXIS.put("D", new int[] {0, -1, 0});
		AXIS.put("R", new int[] {1, 0, 0});
		AXIS.put("L", new int[] {-1, 0, 0});
		AXIS.put("F", new int[] {0, 0, 1});
		AXIS.put("B", new int[] {0, 0, -1});
	}

	static int dot(int[] a, int[] b) {
		return a[0]*b[0] + a[1]*b[1] + a[2]*b[2];
	}

	static double dot(double[] a, double[] b) {
		return a[0]*b[0] + a[1]*b[1] + a[2]*b[2];
	}

	static double[] cross(double[] a, double[] b) {
		return new double[] {a[1]*b[2] - a[2]*b[1], a[2]*b[0] - a[0]*b[2], a[0]*b[1] - a[1]*b[0]};
	}

	static double[] real(int[] v) {
		return new double[] {v[0], v[1], v[2]};
	}

	static double[] unit(double[] v) {
		double l = Math.sqrt(dot(v, v));
		return new double[] {v[0]/l, v[1]/l, v[2]/l};
	}

	/** Somma di vettori moltiplicati ciascuno per il proprio fattore. */
	static double[] sum(double a, double[] u, double b, double[] v, double c, double[] w) {
		return new double[] {a*u[0] + b*v[0] + c*w[0], a*u[1] + b*v[1] + c*w[1], a*u[2] + b*v[2] + c*w[2]};
	}

	/** Ruota v attorno a un asse di lunghezza 1. */
	static double[] rotate(double[] v, double[] axis, double angle) {
		double c = Math.cos(angle);
		return sum(c, v, Math.sin(angle), cross(axis, v), (1 - c)*dot(axis, v), axis);
	}

	/** Un quarto di giro in senso orario, per chi guarda la faccia rivolta verso a dall'esterno. */
	static int[] quarter(int[] v, int[] a) {
		int d = dot(a, v);
		return new int[] {a[0]*d - a[1]*v[2] + a[2]*v[1], a[1]*d - a[2]*v[0] + a[0]*v[2], a[2]*d - a[0]*v[1] + a[1]*v[0]};
	}

	// ==================== Il cubo ====================

	/** Un quadratino colorato: posto del suo pezzo, direzione in cui guarda, colore e posto di partenza. */
	record Tile(int[] p, int[] n, char c, int[] h) {

		/** 1 = centro, 2 = spigolo, 3 = angolo. */
		int kind() {
			return Math.abs(h[0]) + Math.abs(h[1]) + Math.abs(h[2]);
		}
	}

	static final Map<String, Character> CUBE_COLORS = Map.of("U", 'W', "D", 'Y', "F", 'R', "B", 'O', "R", 'B', "L", 'G');
	static final Map<String, Character> GUIDE_COLORS = Map.of("U", 'Y', "D", 'W', "F", 'B', "B", 'G', "R", 'R', "L", 'O');

	static List<Tile> solved(Map<String, Character> colors) {
		List<Tile> out = new ArrayList<>();
		AXIS.forEach((f, n) -> {
			for (int i = -1; i <= 1; i++) {
				for (int j = -1; j <= 1; j++) {
					int[] p = n[0] != 0 ? new int[] {n[0], i, j} : n[1] != 0 ? new int[] {i, n[1], j} : new int[] {i, j, n[2]};
					out.add(new Tile(p, n, colors.get(f), p));
				}
			}
		});
		return out;
	}

	/** Esegue una mossa come R, R', R2, M oppure y (tutto il cubo) e restituisce il nuovo cubo. */
	static List<Tile> turn(List<Tile> cube, String move) {
		String base = move.substring(0, 1);
		boolean whole = base.equals("y");
		int[] a = AXIS.get(whole ? "U" : SLICES.getOrDefault(base, base));
		int layer = SLICES.containsKey(base) ? 0 : 1, quarters = move.endsWith("'") ? 3 : move.endsWith("2") ? 2 : 1;
		List<Tile> out = new ArrayList<>();
		for (Tile t : cube) {
			int[] p = t.p, n = t.n;
			for (int i = 0; i < quarters && (whole || dot(t.p, a) == layer); i++) {
				p = quarter(p, a);
				n = quarter(n, a);
			}
			out.add(new Tile(p, n, t.c, t.h));
		}
		return out;
	}

	static List<Tile> run(List<Tile> cube, String moves) {
		for (String m : moves.split(" ")) {
			cube = turn(cube, m);
		}
		return cube;
	}

	static boolean plain(List<Tile> cube, String face) {
		return cube.stream().filter(t -> dot(t.n, AXIS.get(face)) == 1).map(Tile::c).distinct().count() == 1;
	}

	static boolean isSolved(List<Tile> cube) {
		return AXIS.keySet().stream().allMatch(f -> plain(cube, f));
	}

	static String opposite(String move) {
		return move.endsWith("'") ? move.substring(0, move.length() - 1) : move.endsWith("2") ? move : move + "'";
	}

	/** Le mosse che riportano il cubo a prima della sequenza. */
	static String inverse(String moves) {
		List<String> l = new ArrayList<>();
		for (String m : moves.split(" ")) {
			l.add(0, opposite(m));
		}
		return String.join(" ", l);
	}

	// ==================== Colori e caratteri ====================

	static final Color BACK = new Color(0x0D0D14), SURF = new Color(0x13131C), SURF2 = new Color(0x1C1C28), LINE = new Color(0x26262F), TEXT = new Color(0xEEEFF5), MUTED = new Color(0x8C8CA8),
		ACCENT = new Color(0x7C6AFF), ACCENT2 = new Color(0xFF6B6B), APPLY = new Color(0x6552EE), AMBER = new Color(0xFFB300), CLEAR = new Color(0, true);
	static final Map<Character, Color> STICKERS = Map.of('W', new Color(0xFFFFFF), 'Y', new Color(0xF4FF00), 'R', new Color(0xB71C1C), 'O', new Color(0xFF6D00), 'B', new Color(0x0D47A1), 'G', new Color(0x00C853));
	static final Map<Character, Color> PAINT = Map.of('Y', new Color(0xF4FF00), 'W', new Color(0xFFFFFF), 'R', new Color(0xDF2121), 'O', new Color(0xFF6D00), 'B', new Color(0x1155BE), 'G', new Color(0x00C853));
	static final Map<Character, Color> LEGEND = Map.of('W', new Color(0xF0F0F0), 'Y', new Color(0xFFD600), 'R', new Color(0xF44336), 'O', new Color(0xFF9800), 'B', new Color(0x2196F3), 'G', new Color(0x4CAF50));
	static final Color UNKNOWN = new Color(0x6D6D80), LOW = new Color(0x34344A);

	static Color mix(Color a, Color b, double t) {
		return new Color((int)(a.getRed() + (b.getRed() - a.getRed())*t), (int)(a.getGreen() + (b.getGreen() - a.getGreen())*t), (int)(a.getBlue() + (b.getBlue() - a.getBlue())*t));
	}

	/** I caratteri della pagina; per gli alfabeti che non hanno si passa a quelli del sistema. */
	static final class Type {
		private static final Font SYNE = load(FontData.SYNE), MONO = load(FontData.MONO), SYSTEM = system();

		private static Font load(String data) {
			try {
				return Font.createFont(Font.TRUETYPE_FONT, new ByteArrayInputStream(Base64.getMimeDecoder().decode(data)));
			} catch (FontFormatException | IOException e) {
				return new Font(Font.SANS_SERIF, Font.BOLD, 1);
			}
		}

		private static Font system() {
			boolean segoe = Arrays.asList(GraphicsEnvironment.getLocalGraphicsEnvironment().getAvailableFontFamilyNames()).contains("Segoe UI");
			return new Font(segoe ? "Segoe UI" : Font.SANS_SERIF, Font.PLAIN, 1);
		}

		private static Font fit(Font f, String text, int style, float size) {
			return (f.canDisplayUpTo(text) < 0 ? f : new Font(Font.DIALOG, Font.PLAIN, 1)).deriveFont(style, size);
		}

		static Font title(String text, float size) {
			return SYNE.canDisplayUpTo(text) < 0 ? SYNE.deriveFont(size) : new Font(Font.DIALOG, Font.BOLD, 1).deriveFont(size);
		}

		static Font mono(String text, float size) {
			return fit(MONO, text, Font.PLAIN, size);
		}

		static Font plain(String text, float size) {
			return fit(SYSTEM, text, Font.PLAIN, size);
		}

		static Font bold(String text, float size) {
			return fit(SYSTEM, text, Font.BOLD, size);
		}
	}

	static void smooth(Graphics2D g) {
		g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
		g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
		g.setRenderingHint(RenderingHints.KEY_STROKE_CONTROL, RenderingHints.VALUE_STROKE_PURE);
		g.setRenderingHint(RenderingHints.KEY_FRACTIONALMETRICS, RenderingHints.VALUE_FRACTIONALMETRICS_ON);
	}

	// ==================== Disegni ====================

	/** Un disegno vettoriale con le sue misure in punti. */
	record Drawing(int w, int h, Consumer<Graphics2D> painter) {

		void paint(Graphics g0, double x, double y) {
			Graphics2D g = (Graphics2D)g0.create();
			smooth(g);
			g.translate(x, y);
			painter.accept(g);
			g.dispose();
		}
	}

	/** Icone in un quadrato 16×16: M sposta, L linea, O cerchio (centro e raggio), P poligono pieno. */
	static final Map<String, String> ICONS = Map.ofEntries(
		Map.entry("scramble", "M1 4 L4 4 L11 12 L15 12 M1 12 L4 12 L11 4 L15 4 M12 1 L15 4 L12 7 M12 9 L15 12 L12 15"), Map.entry("reset", "A8 8 6 180 300 P7 0 1 3 6 6"),
		Map.entry("cw", "A8 8 6 60 300 P9 0 15 3 10 6"), Map.entry("ccw", "A8 8 6 180 300 P7 0 1 3 6 6"),
		Map.entry("undo", "M6 2 L2 6 L6 10 M2 6 L10 6 L13 8 L13 11 L10 13 L6 13"), Map.entry("guide", "M8 4 L8 14 M8 4 L5 2 L1 2 L1 12 L5 12 L8 14 L11 12 L15 12 L15 2 L11 2 L8 4"),
		Map.entry("left", "P12 2 3 8 12 14"), Map.entry("right", "P4 2 13 8 4 14"), Map.entry("up", "P2 12 8 3 14 12"), Map.entry("down", "P2 4 8 13 14 4"),
		Map.entry("start", "P14 2 5 8 14 14 M3 3 L3 13"), Map.entry("end", "P2 2 11 8 2 14 M13 3 L13 13"), Map.entry("close", "M3 3 L13 13 M13 3 L3 13"), Map.entry("menu", "M3 6 L8 11 L13 6"),
		Map.entry("next", "M2 8 L14 8 M9 3 L14 8 L9 13")
	);

	/** L'icona prende il colore già impostato, così segue lo stato del pulsante. */
	static Drawing icon(String name, int size) {
		return new Drawing(size, size, g -> {
			g.scale(size/16.0, size/16.0);
			g.setStroke(new BasicStroke(1.8f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
			Path2D line = new Path2D.Double();
			for (String part : ICONS.get(name).split(" (?=[MLOPA])")) {
				double[] n = Arrays.stream(part.substring(1).split(" ")).mapToDouble(Double::parseDouble).toArray();
				switch (part.charAt(0)) {
					case 'M' -> line.moveTo(n[0], n[1]);
					case 'L' -> line.lineTo(n[0], n[1]);
					case 'A' -> g.draw(new Arc2D.Double(n[0] - n[2], n[1] - n[2], 2*n[2], 2*n[2], n[3], n[4], Arc2D.OPEN));
					default -> g.fill(polygon(n));
				}
			}
			g.draw(line);
		});
	}

	static Path2D polygon(double... n) {
		Path2D p = new Path2D.Double();
		p.moveTo(n[0], n[1]);
		for (int i = 2; i < n.length; i += 2) {
			p.lineTo(n[i], n[i + 1]);
		}
		p.closePath();
		return p;
	}

	static Drawing swatch(Color c, int size) {
		return new Drawing(size, size, g -> {
			g.setColor(c);
			g.fill(new RoundRectangle2D.Double(0, 0, size, size, 4, 4));
		});
	}

	static void text(Graphics2D g, String s, Font f, double x, double y) {
		TextLayout t = new TextLayout(s, f, new FontRenderContext(null, true, true));
		Rectangle2D b = t.getBounds();
		t.draw(g, (float)(x - b.getCenterX()), (float)(y - b.getCenterY()));
	}

	/** Le bandiere delle lingue, disegnate in un quadro 28×18. */
	static Drawing flag(String code) {
		return new Drawing(28, 18, g -> {
			g.clip(new RoundRectangle2D.Double(0, 0, 28, 18, 4, 4));
			switch (code) {
				case "en" -> union(g);
				case "it" -> bands(g, true, 0x008D46, 0xF4F5F0, 0xD2232C);
				case "fr" -> bands(g, true, 0x002395, 0xFFFFFF, 0xED2939);
				case "es" -> bands(g, false, 0xC60B1E, 0xFFC400, 0xFFC400, 0xC60B1E);
				case "de" -> bands(g, false, 0x000000, 0xDD0000, 0xFFCE00);
				case "pt" -> bands(g, true, 0x006600, 0x006600, 0xFF0000, 0xFF0000, 0xFF0000);
				case "ro" -> bands(g, true, 0x002B7F, 0xFCD116, 0xCE1126);
				case "uk" -> bands(g, false, 0x0057B7, 0xFFD700);
				case "el" -> {
					bands(g, false, 0x005BAE, 0xFFFFFF, 0x005BAE, 0xFFFFFF, 0x005BAE, 0xFFFFFF, 0x005BAE, 0xFFFFFF, 0x005BAE);
					bar(g, 0x005BAE, 0, 0, 10, 10);
					bar(g, 0xFFFFFF, 4, 0, 2, 10);
					bar(g, 0xFFFFFF, 0, 4, 10, 2);
				}
				case "la" -> {
					bands(g, false, 0x800000);
					g.setColor(new Color(0xFFD700));
					g.draw(new Rectangle2D.Double(4, 4, 20, 10));
					text(g, "SPQR", new Font(Font.SERIF, Font.BOLD, 6), 14, 9);
				}
				case "zh" -> {
					bands(g, false, 0xDE2110);
					g.setColor(new Color(0xFFDE00));
					g.fill(star(6, 6, 3.4, -90));
					double[][] small = {{11.5, 2.4}, {13.6, 4.8}, {13.6, 7.8}, {11.5, 10}};
					for (double[] s : small) {
						g.fill(star(s[0], s[1], 1.2, Math.toDegrees(Math.atan2(6 - s[1], 6 - s[0]))));
					}
				}
				default -> {
					bands(g, false, 0xFFFFFF);
					g.setColor(new Color(0xBC002D));
					g.fill(new Ellipse2D.Double(8.6, 3.6, 10.8, 10.8));
				}
			}
		});
	}

	private static void bar(Graphics2D g, int rgb, double x, double y, double w, double h) {
		g.setColor(new Color(rgb));
		g.fill(new Rectangle2D.Double(x, y, w, h));
	}

	private static void bands(Graphics2D g, boolean upright, int... colors) {
		for (int i = 0; i < colors.length; i++) {
			double w = 28.0/colors.length, h = 18.0/colors.length;
			bar(g, colors[i], upright ? i*w : 0, upright ? 0 : i*h, upright ? 28 - i*w : 28, upright ? 18 : 18 - i*h);
		}
	}

	private static Path2D star(double x, double y, double r, double turn) {
		double[] n = new double[20];
		for (int i = 0; i < 10; i++) {
			double a = Math.toRadians(turn + 36*i), l = i%2 == 0 ? r : r*0.382;
			n[2*i] = x + l*Math.cos(a);
			n[2*i + 1] = y + l*Math.sin(a);
		}
		return polygon(n);
	}

	private static void union(Graphics2D g) {
		bands(g, false, 0x012169);
		double[][] red = {{0, 0, 14, 9, 0, 1}, {28, 18, 14, 9, 0, -1}, {28, 0, 14, 9, 0, -1}, {0, 18, 14, 9, 0, 1}};
		g.setColor(Color.WHITE);
		g.setStroke(new BasicStroke(3.6f, BasicStroke.CAP_BUTT, BasicStroke.JOIN_MITER));
		g.draw(new Line2D.Double(0, 0, 28, 18));
		g.draw(new Line2D.Double(28, 0, 0, 18));
		g.setColor(new Color(0xC8102E));
		g.setStroke(new BasicStroke(1.2f));
		for (double[] r : red) {
			g.draw(new Line2D.Double(r[0], r[1] + r[5]*0.7, r[2], r[3] + r[5]*0.7));
		}
		bar(g, 0xFFFFFF, 11, 0, 6, 18);
		bar(g, 0xFFFFFF, 0, 6, 28, 6);
		bar(g, 0xC8102E, 12.2, 0, 3.6, 18);
		bar(g, 0xC8102E, 0, 7.2, 28, 3.6);
	}

	// ==================== Disegni del cubo nella guida ====================

	static final class Art {
		static final List<Tile> SOLVED = solved(GUIDE_COLORS);
		private static final double YAW = Math.toRadians(-28), PITCH = Math.toRadians(22);
		private static final double[] VIEW = {-Math.sin(YAW)*Math.cos(PITCH), Math.sin(PITCH), Math.cos(YAW)*Math.cos(PITCH)};

		/** Quali quadratini hanno importanza in ogni fase: gli altri restano grigi. */
		static Function<Tile, Color> mask(String name) {
			return t -> {
				int y = t.h[1], k = t.kind();
				boolean shown = switch (name) {
					case "whiteCross" -> k == 1 || y == -1 && k == 2;
					case "l1" -> k == 1 || y == -1;
					case "l2" -> y <= 0;
					case "cross" -> y < 1 || k == 1 || k == 2 && t.c == 'Y';
					case "floor" -> y < 1 || t.c == 'Y';
					case "corners" -> y < 1 || k != 2 || t.c == 'Y';
					default -> true;
				};
				return shown ? PAINT.get(t.c) : UNKNOWN;
			};
		}

		static double[] project(double x, double y, double z) {
			double depth = z*Math.cos(YAW) - x*Math.sin(YAW);
			return new double[] {x*Math.cos(YAW) + z*Math.sin(YAW), depth*Math.sin(PITCH) - y*Math.cos(PITCH)};
		}

		private static Path2D square(double[] c, int[] n, double half) {
			double[] u = real(AXIS.get(n[0] != 0 ? "U" : "R")), w = real(AXIS.get(n[2] != 0 ? "U" : "F")), out = new double[8];
			int[][] corners = {{1, 1}, {1, -1}, {-1, -1}, {-1, 1}};
			for (int i = 0; i < 4; i++) {
				double[] p = sum(1, c, corners[i][0]*half, u, corners[i][1]*half, w), q = project(p[0], p[1], p[2]);
				out[2*i] = q[0];
				out[2*i + 1] = q[1];
			}
			return polygon(out);
		}

		/** Prepara la scala perché il rettangolo indicato riempia il disegno. */
		private static Drawing view(double x, double y, double w, double h, int width, int height, Consumer<Graphics2D> painter) {
			return new Drawing(width, height, g -> {
				double k = Math.min(width/w, height/h);
				g.translate((width - w*k)/2, (height - h*k)/2);
				g.scale(k, k);
				g.translate(-x, -y);
				painter.accept(g);
			});
		}

		private static void cube(Graphics2D g, List<Tile> cube, Function<Tile, Color> paint, boolean whiteUp, boolean dots) {
			g.setColor(Color.BLACK);
			g.setStroke(new BasicStroke(0.14f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
			for (String f : List.of("U", "F", "R")) {
				int[] n = AXIS.get(f);
				Path2D s = square(sum(1.5, real(n), 0, VIEW, 0, VIEW), n, 1.5);
				g.fill(s);
				g.draw(s);
			}
			for (Tile t : cube) {
				int[] p = whiteUp ? new int[] {t.p[2], -t.p[1], t.p[0]} : t.p, n = whiteUp ? new int[] {t.n[2], -t.n[1], t.n[0]} : t.n;
				Color c = paint.apply(t);
				g.setColor(c);
				if (n[0] + n[1] + n[2] == 1) {
					g.fill(square(sum(1, real(p), 0.5, real(n), 0, VIEW), n, 0.43));
				} else if (dots && p[1] == 1 && n[1] == 0 && c.equals(PAINT.get('Y'))) {
					double[] q = n[0] != 0 ? project(-1.95, 1.5, p[2]) : project(p[0], 1.5, -1.95);
					g.fill(new Ellipse2D.Double(q[0] - 0.22, q[1] - 0.22, 0.44, 0.44));
				}
			}
		}

		static Drawing iso(List<Tile> cube, Function<Tile, Color> paint, int size, boolean whiteUp, boolean dots) {
			return view(-2.45, -2.4, 4.9, 4.9, size, size, g -> cube(g, cube, paint, whiteUp, dots));
		}

		/** La faccia in alto vista da sopra, con la fila superiore delle facce laterali. */
		static Drawing top(List<Tile> cube, Function<Tile, Color> paint, int size) {
			return view(0, 0, 4.5, 4.5, size, size, g -> {
				g.setColor(Color.BLACK);
				g.fill(new RoundRectangle2D.Double(0.7, 0.7, 3.1, 3.1, 0.2, 0.2));
				for (Tile t : cube) {
					if (t.p[1] == 1) {
						double w = t.n[0] != 0 ? 0.5 : 0.9, h = t.n[2] != 0 ? 0.5 : 0.9;
						double x = t.n[0] == 1 ? 3.9 : t.n[0] == -1 ? 0.1 : t.p[0] + 1.8, y = t.n[2] == 1 ? 3.9 : t.n[2] == -1 ? 0.1 : t.p[2] + 1.8;
						g.setColor(paint.apply(t));
						g.fill(new RoundRectangle2D.Double(x, y, w, h, 0.16, 0.16));
					}
				}
			});
		}

		/** Una mossa: lo strato che gira in evidenza e una freccia che indica il verso. */
		static Drawing move(String token, int size) {
			boolean whole = token.startsWith("y");
			int[] a = AXIS.get(whole ? "U" : token.substring(0, 1));
			return view(-3.1, -3.1, 6.2, 6.2, size, size, g -> {
				cube(g, SOLVED, t -> !whole && dot(t.p, a) == 1 ? AMBER : LOW, false, false);
				arrow(g, real(a), whole ? 0 : 1, whole ? 2.55 : 2.35, !token.endsWith("'"));
			});
		}

		private static void arrow(Graphics2D g, double[] axis, double level, double radius, boolean clockwise) {
			double[] u = real(AXIS.get(axis[1] != 0 ? "F" : "U")), w = cross(axis, u);
			double mid = Math.atan2(dot(VIEW, w), dot(VIEW, u));
			double[][] pts = new double[25][];
			Path2D path = new Path2D.Double();
			for (int i = 0; i <= 24; i++) {
				double th = mid + (clockwise ? -1 : 1)*(i/12.0 - 1)*1.3;
				double[] p = sum(level, axis, radius*Math.cos(th), u, radius*Math.sin(th), w);
				pts[i] = project(p[0], p[1], p[2]);
				if (i == 0) {
					path.moveTo(pts[i][0], pts[i][1]);
				} else {
					path.lineTo(pts[i][0], pts[i][1]);
				}
			}
			double x = pts[24][0], y = pts[24][1], l = Math.max(1e-6, Math.hypot(x - pts[22][0], y - pts[22][1])), dx = (x - pts[22][0])/l, dy = (y - pts[22][1])/l;
			Path2D head = polygon(x + dx*0.8, y + dy*0.8, x - dy*0.55, y + dx*0.55, x + dy*0.55, y - dx*0.55);
			g.setColor(SURF);
			g.setStroke(new BasicStroke(0.75f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
			g.draw(path);
			g.setStroke(new BasicStroke(0.4f));
			g.draw(head);
			g.setColor(Color.WHITE);
			g.fill(head);
			g.setStroke(new BasicStroke(0.36f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
			g.draw(path);
		}

		static Drawing faceNames() {
			Map<String, double[]> places = Map.of("U", new double[] {0, 1.5, 0}, "F", new double[] {0, 0, 1.5}, "R", new double[] {1.5, 0, 0}, "L", new double[] {-3, 0, 0.8}, "B", new double[] {1.6, 1, -3.2}, "D", new double[] {0, -3, 0.8});
			return view(-3.6, -3.2, 7.2, 6.8, 200, 189, g -> {
				cube(g, SOLVED, mask("all"), false, false);
				places.forEach((f, p) -> {
					double[] q = project(p[0], p[1], p[2]);
					g.setColor(f.equals("U") ? Color.BLACK : "FR".contains(f) ? Color.WHITE : AMBER);
					text(g, f, new Font(Font.SANS_SERIF, Font.BOLD, 1).deriveFont(0.9f), q[0], q[1]);
				});
			});
		}

		/** Il cubo aperto in piano. */
		static Drawing net() {
			Map<String, int[]> places = Map.of("U", new int[] {1, 0}, "L", new int[] {0, 1}, "F", new int[] {1, 1}, "R", new int[] {2, 1}, "B", new int[] {3, 1}, "D", new int[] {1, 2});
			return view(0, 0, 12.8, 9.6, 260, 195, g -> places.forEach((f, at) -> {
				double x = at[0]*3.2, y = at[1]*3.2;
				g.setColor(Color.BLACK);
				g.fill(new RoundRectangle2D.Double(x, y, 3.1, 3.1, 0.3, 0.3));
				g.setColor(PAINT.get(GUIDE_COLORS.get(f)));
				for (int i = 0; i < 9; i++) {
					g.fill(new RoundRectangle2D.Double(x + 0.1 + i%3, y + 0.1 + i/3, 0.9, 0.9, 0.16, 0.16));
				}
				g.setColor("UD".contains(f) ? Color.BLACK : Color.WHITE);
				text(g, f, new Font(Font.SANS_SERIF, Font.BOLD, 1).deriveFont(0.75f), x + 1.55, y + 1.55);
			}));
		}
	}

	// ==================== Casi e algoritmi della guida ====================

	static final class Cases {
		static final Map<String, String> ALG = new LinkedHashMap<>(), NAME = Map.of("A", "A", "simA", "sim(A)", "B", "B", "C", "C", "simC", "sim(C)", "D", "D", "simD", "sim(D)");
		static final Map<String, String[]> STEPS = Map.of(
			"l2", new String[] {"A", "simA"}, "cross", new String[] {"B", "B y2", "B"}, "floor", new String[] {"C", "simC", "C y2 simC", "C simC", "C y' simC", "C C", "C y C"},
			"corners", new String[] {"D", "simD", "U'", "D U"}, "edges", new String[] {"C y simC", "simC y' C", "C y simC"}
		);
		static final Map<String, List<List<Tile>>> STARTS = new HashMap<>();
		static final Map<String, int[]> NEXT = new HashMap<>(Map.of("cross", new int[] {2, 3, 0}, "corners", new int[] {0, 0, 1, 0}));

		static {
			ALG.put("A", "U R U' R' U' F' U F");
			ALG.put("simA", "U' L' U L U F U' F'");
			ALG.put("B", "R' U' F' U F R");
			ALG.put("C", "R U R' U R U U R'");
			ALG.put("simC", "L' U' L U' L' U' U' L");
			ALG.put("D", "R' F R' B B R F' R' B B R R");
			ALG.put("simD", "L F' L B' B' L' F L B' B' L' L'");
			// le situazioni di partenza si ricavano eseguendo gli algoritmi all'indietro dal cubo risolto
			List<Tile> third = before(moves("cross", 2), Art.SOLVED), second = before(moves("cross", 1), third), corner = before(moves("corners", 0), Art.SOLVED);
			STARTS.put("l2", List.of(before(ALG.get("A"), Art.SOLVED), before(ALG.get("simA"), Art.SOLVED)));
			STARTS.put("cross", List.of(before(ALG.get("B"), second), second, third));
			STARTS.put("floor", IntStream.range(0, 7).mapToObj(k -> before(moves("floor", k), Art.SOLVED)).toList());
			STARTS.put("corners", List.of(corner, before(ALG.get("simD"), Art.SOLVED), run(corner, "U"), before(moves("corners", 3), Art.SOLVED)));
			String four = ALG.get("C") + " y " + ALG.get("simC") + " y " + ALG.get("simC") + " y' " + ALG.get("C") + " y'";
			STARTS.put("edges", List.of(before(moves("edges", 0), Art.SOLVED), before(moves("edges", 1), Art.SOLVED), run(Art.SOLVED, four)));
			List<Tile> after = run(STARTS.get("edges").get(2), moves("edges", 2));
			boolean mirrored = List.of("y", "y2", "y'", "y2 y2").stream().anyMatch(y -> isSolved(run(run(after, y), moves("edges", 1))));
			NEXT.put("edges", new int[] {0, 0, mirrored ? 2 : 1});
		}

		/** Le mosse di un caso, con gli algoritmi scritti per esteso. */
		static String moves(String id, int k) {
			List<String> l = new ArrayList<>();
			for (String x : STEPS.get(id)[k].split(" ")) {
				l.add(ALG.getOrDefault(x, x));
			}
			return String.join(" ", l);
		}

		/** Il cubo prima della sequenza, ricolorato in modo che il blu sia di fronte. */
		private static List<Tile> before(String moves, List<Tile> end) {
			String order = "BRGO";
			List<Tile> s = run(end, inverse(moves));
			int shift = order.indexOf(s.stream().filter(t -> t.p[0] == 0 && t.p[1] == 0 && t.p[2] == 1).findFirst().get().c);
			return s.stream().map(t -> new Tile(t.p, t.n, order.indexOf(t.c) < 0 ? t.c : order.charAt((order.indexOf(t.c) - shift + 4)%4), t.h)).toList();
		}
	}

	// ==================== Componenti ====================

	/** Un componente la cui altezza dipende dalla larghezza che gli si dà. */
	interface Tall {
		int heightFor(int width);
	}

	static int high(Component c, int width) {
		return c instanceof Tall ? ((Tall)c).heightFor(width) : c.getPreferredSize().height;
	}

	/** Contenitore che dispone i figli e sa quanto diventa alto; anche dentro una zona che scorre. */
	abstract static class Fluid extends JPanel implements Tall, Scrollable {
		private static final long serialVersionUID = 1L;

		Fluid(Component... all) {
			super(null);
			setOpaque(false);
			for (Component c : all) {
				add(c);
			}
		}

		/** Dispone i figli nella larghezza utile e restituisce l'altezza occupata; con apply falso misura soltanto. */
		abstract int arrange(int x, int y, int w, boolean apply);

		@Override
		public int heightFor(int width) {
			Insets in = getInsets();
			return in.top + in.bottom + arrange(in.left, in.top, width - in.left - in.right, false);
		}

		@Override
		public void doLayout() {
			Insets in = getInsets();
			arrange(in.left, in.top, getWidth() - in.left - in.right, true);
		}

		@Override
		public Dimension getPreferredSize() {
			int w = getParent() instanceof JViewport ? getParent().getWidth() : isPreferredSizeSet() ? super.getPreferredSize().width : getWidth();
			return new Dimension(w, heightFor(Math.max(1, w)));
		}

		static void place(Component c, int x, int y, int w, int h, boolean apply) {
			if (apply) {
				c.setBounds(x, y, w, h);
			}
		}

		@Override
		public Dimension getPreferredScrollableViewportSize() {
			return getPreferredSize();
		}

		@Override
		public int getScrollableUnitIncrement(Rectangle r, int orientation, int direction) {
			return 24;
		}

		@Override
		public int getScrollableBlockIncrement(Rectangle r, int orientation, int direction) {
			return Math.max(24, r.height - 40);
		}

		@Override
		public boolean getScrollableTracksViewportWidth() {
			return true;
		}

		@Override
		public boolean getScrollableTracksViewportHeight() {
			return false;
		}
	}

	/** Uno sotto l'altro, a tutta larghezza. */
	static class Column extends Fluid {
		private static final long serialVersionUID = 1L;
		private final int gap;

		Column(int gap, Component... all) {
			super(all);
			this.gap = gap;
		}

		@Override
		int arrange(int x, int y, int w, boolean apply) {
			int at = 0;
			for (Component c : getComponents()) {
				int h = high(c, w);
				place(c, x, y + at, w, h, apply);
				at += h + gap;
			}
			return Math.max(0, at - gap);
		}
	}

	/** Uno accanto all'altro, andando a capo quando non c'è più posto. */
	static final class Flow extends Fluid {
		private static final long serialVersionUID = 1L;
		private final int gap;
		private final boolean centered;

		Flow(int gap, boolean centered, Component... all) {
			super(all);
			this.gap = gap;
			this.centered = centered;
		}

		@Override
		int arrange(int x, int y, int w, boolean apply) {
			Component[] all = getComponents();
			int at = 0;
			for (int i = 0; i < all.length; ) {
				int used = 0, tall = 0, j = i;
				while (j < all.length && (j == i || used + all[j].getPreferredSize().width <= w)) {
					used += all[j].getPreferredSize().width + gap;
					tall = Math.max(tall, high(all[j], Math.min(w, all[j].getPreferredSize().width)));
					j++;
				}
				int left = centered ? Math.max(0, (w - used + gap)/2) : 0;
				for (; i < j; i++) {
					int cw = Math.min(w, all[i].getPreferredSize().width), ch = high(all[i], cw);
					place(all[i], x + left, y + at + (tall - ch)/2, cw, ch, apply);
					left += cw + gap;
				}
				at += tall + gap;
			}
			return Math.max(0, at - gap);
		}
	}

	/** Caselle tutte uguali: quante ne stanno in una riga dipende dalla larghezza minima. */
	static final class Grid extends Fluid {
		private static final long serialVersionUID = 1L;
		private final int gap, least;

		Grid(int gap, int least, Component... all) {
			super(all);
			this.gap = gap;
			this.least = least;
		}

		@Override
		int arrange(int x, int y, int w, boolean apply) {
			Component[] all = getComponents();
			int cols = Math.max(1, (w + gap)/(least + gap)), at = 0;
			for (int i = 0; i < all.length; i += cols) {
				int tall = 0;
				for (int j = i; j < Math.min(all.length, i + cols); j++) {
					tall = Math.max(tall, high(all[j], cell(w, cols, 0)));
				}
				for (int j = i; j < Math.min(all.length, i + cols); j++) {
					int c = j - i, left = c*(w + gap)/cols;
					place(all[j], x + left, y + at, (c + 1)*(w + gap)/cols - gap - left, tall, apply);
				}
				at += tall + gap;
			}
			return Math.max(0, at - gap);
		}

		private int cell(int w, int cols, int c) {
			return (c + 1)*(w + gap)/cols - gap - c*(w + gap)/cols;
		}
	}

	/** Una riga sola, in cui il componente "wide" prende tutto lo spazio che avanza. */
	static final class Row extends Fluid {
		private static final long serialVersionUID = 1L;
		private final int gap, wide;

		Row(int gap, int wide, Component... all) {
			super(all);
			this.gap = gap;
			this.wide = wide;
		}

		@Override
		int arrange(int x, int y, int w, boolean apply) {
			Component[] all = getComponents();
			int rest = w - gap*(all.length - 1), tall = 0, left = 0;
			for (int i = 0; i < all.length; i++) {
				rest -= i == wide ? 0 : all[i].getPreferredSize().width;
			}
			for (int i = 0; i < all.length; i++) {
				tall = Math.max(tall, high(all[i], i == wide ? Math.max(20, rest) : all[i].getPreferredSize().width));
			}
			for (int i = 0; i < all.length; i++) {
				int cw = i == wide ? Math.max(20, rest) : all[i].getPreferredSize().width, ch = high(all[i], cw);
				place(all[i], x + left, y + (tall - ch)/2, cw, ch, apply);
				left += cw + gap;
			}
			return tall;
		}
	}

	/** Righe di testo già spezzate, pronte da disegnare; riconosce il grassetto scritto tra <b> e </b>. */
	static final class Lines {
		final List<TextLayout> rows = new ArrayList<>();
		float height, width;

		Lines(String text, Font font, float room) {
			String bare = text.replaceAll("</?b>", "");
			if (bare.isEmpty()) {
				return;
			}
			AttributedString s = new AttributedString(bare);
			s.addAttribute(TextAttribute.FONT, font);
			Matcher m = Pattern.compile("<b>(.*?)</b>").matcher(text);
			for (int k = 0; m.find(); k++) {
				s.addAttribute(TextAttribute.FONT, font.deriveFont(Font.BOLD), m.start() - 7*k, m.start() - 7*k + m.group(1).length());
			}
			LineBreakMeasurer lines = new LineBreakMeasurer(s.getIterator(), new FontRenderContext(null, true, true));
			while (lines.getPosition() < bare.length()) {
				TextLayout t = lines.nextLayout(Math.max(20, room));
				rows.add(t);
				height += step(t);
				width = Math.max(width, t.getAdvance());
			}
		}

		private static float step(TextLayout t) {
			return (t.getAscent() + t.getDescent())*1.14f;
		}

		void draw(Graphics2D g, float x, float y, float w, boolean centered) {
			for (TextLayout t : rows) {
				t.draw(g, centered ? x + (w - t.getAdvance())/2 : x, y + (step(t) - t.getAscent() - t.getDescent())/2 + t.getAscent());
				y += step(t);
			}
		}
	}

	/** Testo che va a capo da solo. */
	static final class Words extends JComponent implements Tall {
		private static final long serialVersionUID = 1L;
		private String text;
		private final Font font;
		private final boolean centered;
		private int least;

		Words(String text, Font font, Color color, boolean centered) {
			this.text = text;
			this.font = font;
			this.centered = centered;
			setForeground(color);
		}

		Words least(int height) {
			least = height;
			return this;
		}

		void set(String s) {
			text = s;
			revalidate();
			repaint();
		}

		@Override
		public int heightFor(int width) {
			return Math.max(least, (int)Math.ceil(new Lines(text, font, width).height));
		}

		@Override
		public Dimension getPreferredSize() {
			Lines l = new Lines(text, font, 10000);
			return new Dimension((int)Math.ceil(l.width) + 1, Math.max(least, (int)Math.ceil(l.height)));
		}

		@Override
		protected void paintComponent(Graphics g0) {
			Graphics2D g = (Graphics2D)g0.create();
			smooth(g);
			g.setColor(getForeground());
			Lines l = new Lines(text, font, getWidth());
			l.draw(g, 0, (getHeight() - l.height)/2, getWidth(), centered);
			g.dispose();
		}
	}

	static final class Picture extends JComponent {
		private static final long serialVersionUID = 1L;
		private transient Drawing drawing;

		Picture(Drawing d) {
			set(d);
		}

		void set(Drawing d) {
			drawing = d;
			setPreferredSize(new Dimension(d.w, d.h));
			repaint();
		}

		@Override
		protected void paintComponent(Graphics g) {
			drawing.paint(g, (getWidth() - drawing.w)/2.0, (getHeight() - drawing.h)/2.0);
		}
	}

	enum Look {
		PLAIN, MAIN, DANGER, APPLY, ROUND, FLAG, CHIP
	}

	/** Pulsante piatto: un disegno, un testo che va a capo e una seconda riga più tenue, tutti facoltativi. */
	static final class Btn extends JButton implements Tall {
		private static final long serialVersionUID = 1L;
		private final Look look;
		private transient Drawing art;
		private String label = "", second = "";
		private Font font, small;
		private boolean above, after, left, active, done;
		private int padX = 6, padY = 6, least;

		Btn(Look look, Runnable action) {
			this.look = look;
			setFocusable(false);
			setBorder(null);
			setContentAreaFilled(false);
			setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
			addActionListener(_ -> action.run());
		}

		Btn text(String s, Font f) {
			label = s;
			font = f;
			getAccessibleContext().setAccessibleName(s);
			repaint();
			return this;
		}

		Btn second(String s, Font f) {
			second = s;
			small = f;
			return this;
		}

		Btn art(Drawing d) {
			art = d;
			return this;
		}

		/** Il disegno sta sopra il testo. */
		Btn above() {
			above = true;
			return this;
		}

		/** Il disegno sta dopo il testo. */
		Btn after() {
			after = true;
			return this;
		}

		Btn left() {
			left = true;
			return this;
		}

		Btn pad(int x, int y, int height) {
			padX = x;
			padY = y;
			least = height;
			return this;
		}

		Btn tip(String s) {
			setToolTipText(s);
			return this;
		}

		void mark(boolean on, boolean past) {
			active = on;
			done = past;
			repaint();
		}

		private int beside() {
			return art == null || above ? 0 : art.w + (label.isEmpty() ? 0 : 6);
		}

		private int over() {
			return art == null || !above ? 0 : art.h + (label.isEmpty() ? 0 : 2);
		}

		private Lines lines(String s, Font f, float room) {
			return new Lines(s, f == null ? getFont() : f, room);
		}

		@Override
		public int heightFor(int width) {
			float room = width - 2*padX - beside();
			int h = (int)Math.ceil(lines(label, font, room).height + lines(second, small, room).height);
			return Math.max(least, 2*padY + Math.max(over() + h, art == null || above ? 0 : art.h));
		}

		@Override
		public Dimension getPreferredSize() {
			int w = (int)Math.ceil(Math.max(lines(label, font, 10000).width, lines(second, small, 10000).width)) + 2 + beside();
			w = Math.max(w, above ? art.w : 0) + 2*padX;
			return new Dimension(w, heightFor(w));
		}

		@Override
		protected void paintComponent(Graphics g0) {
			Graphics2D g = (Graphics2D)g0.create();
			smooth(g);
			boolean over = getModel().isRollover() && isEnabled(), down = getModel().isPressed() && over;
			float alpha = !isEnabled() ? 0.35f : look == Look.FLAG && !active ? over ? 0.85f : 0.5f : 1;
			g.setComposite(AlphaComposite.SrcOver.derive(alpha));
			Color fill = switch (look) {
				case PLAIN -> over ? ACCENT : SURF2;
				case MAIN -> over ? mix(ACCENT, Color.WHITE, 0.18) : ACCENT;
				case DANGER -> over ? ACCENT2 : SURF2;
				case APPLY -> over ? mix(APPLY, Color.WHITE, 0.15) : APPLY;
				case ROUND -> over ? ACCENT : SURF;
				case FLAG -> CLEAR;
				case CHIP -> active ? AMBER : done ? mix(SURF2, STICKERS.get('G'), 0.22) : over ? mix(SURF2, ACCENT, 0.25) : SURF2;
			};
			fill = look == Look.PLAIN && active ? mix(SURF2, ACCENT, 0.3) : fill;
			double w = getWidth() - 1, h = getHeight() - 1, arc = look == Look.ROUND ? h : look == Look.FLAG ? 8 : 14;
			if (down) {
				g.translate(w*0.02, h*0.02);
				g.scale(0.96, 0.96);
			}
			g.setColor(fill);
			g.fill(new RoundRectangle2D.Double(0.5, 0.5, w, h, arc, arc));
			g.setColor(active && look != Look.CHIP ? ACCENT : look == Look.PLAIN || look == Look.CHIP || look == Look.ROUND || look == Look.DANGER ? LINE : CLEAR);
			g.setStroke(new BasicStroke(look == Look.FLAG ? 2 : 1));
			g.draw(new RoundRectangle2D.Double(look == Look.FLAG ? 1 : 0.5, look == Look.FLAG ? 1 : 0.5, look == Look.FLAG ? w - 1 : w, look == Look.FLAG ? h - 1 : h, arc, arc));
			content(g, look == Look.CHIP && active ? Color.BLACK : look == Look.APPLY || look == Look.MAIN || over ? Color.WHITE : TEXT);
			g.dispose();
		}

		private void content(Graphics2D g, Color color) {
			float room = getWidth() - 2*padX - beside();
			Lines a = lines(label, font, room), b = lines(second, small, room);
			float wide = Math.max(a.width, b.width), tall = a.height + b.height, y = (getHeight() - tall - over())/2 + over();
			float x = left ? padX + beside() : padX + (room - wide)/2 + (after ? 0 : beside());
			g.setColor(color);
			if (art != null) {
				double ax = above ? (getWidth() - art.w)/2.0 : after ? x + wide + 6 : label.isEmpty() ? (getWidth() - art.w)/2.0 : x - beside();
				art.paint(g, ax, above ? y - over() : (getHeight() - art.h)/2.0);
			}
			a.draw(g, x, y, wide, !left);
			g.setColor(look == Look.CHIP || color == Color.WHITE ? color : MUTED);
			b.draw(g, x, y + a.height, wide, !left);
		}
	}

	/** Zona che scorre in verticale, con una barra sottile. */
	static JScrollPane scroll(Fluid view) {
		JScrollPane s = new JScrollPane(view, JScrollPane.VERTICAL_SCROLLBAR_ALWAYS, JScrollPane.HORIZONTAL_SCROLLBAR_NEVER);
		s.setBorder(null);
		s.setOpaque(false);
		s.getViewport().setOpaque(false);
		s.setFocusable(false);
		JScrollBar bar = s.getVerticalScrollBar();
		bar.setOpaque(false);
		bar.setPreferredSize(new Dimension(8, 8));
		bar.setUI(new BasicScrollBarUI() {
			@Override
			protected void paintTrack(Graphics g, JComponent c, Rectangle r) {
			}

			@Override
			protected void paintThumb(Graphics g0, JComponent c, Rectangle r) {
				Graphics2D g = (Graphics2D)g0.create();
				smooth(g);
				g.setColor(isDragging || isThumbRollover() ? ACCENT : new Color(0x3A3A50));
				g.fill(new RoundRectangle2D.Double(r.x + 2, r.y + 1, 5, r.height - 2, 5, 5));
				g.dispose();
			}

			@Override
			protected JButton createDecreaseButton(int orientation) {
				return none();
			}

			@Override
			protected JButton createIncreaseButton(int orientation) {
				return none();
			}

			private JButton none() {
				JButton b = new JButton();
				b.setPreferredSize(new Dimension());
				return b;
			}
		});
		s.getViewport().addComponentListener(new ComponentAdapter() {
			@Override
			public void componentResized(ComponentEvent e) {
				view.revalidate();
			}
		});
		return s;
	}

	/** Riquadro arrotondato di sfondo per un contenuto. */
	static Column card(int gap, Color fill, Color line, Component... all) {
		Column p = new Column(gap, all) {
			private static final long serialVersionUID = 1L;

			@Override
			protected void paintComponent(Graphics g0) {
				Graphics2D g = (Graphics2D)g0.create();
				smooth(g);
				g.setColor(fill);
				g.fill(new RoundRectangle2D.Double(0.5, 0.5, getWidth() - 1, getHeight() - 1, 16, 16));
				g.setColor(line);
				g.draw(new RoundRectangle2D.Double(0.5, 0.5, getWidth() - 1, getHeight() - 1, 16, 16));
				g.dispose();
			}
		};
		p.setBorder(BorderFactory.createEmptyBorder(10, 13, 10, 13));
		return p;
	}

	// ==================== La scena 3D ====================

	/** Il cubo in prospettiva: niente scheda grafica, solo poligoni disegnati dal più lontano al più vicino. */
	final class Scene extends JPanel {
		private static final long serialVersionUID = 5192837465019283746L;
		private static final double STEP = 1.05, BODY = 0.5, STICKER = 0.43, LIFT = 0.525;
		private static final double[] LIGHT = unit(new double[] {5, 8, 6});
		private static final Color DARK = new Color(0x111111);
		double[] out = {Math.sin(0.85)*Math.sin(0.6), Math.cos(0.85), Math.sin(0.85)*Math.cos(0.6)}, up = {0, 1, 0};
		double distance = 8.5, angle;
		String moving;
		private final Btn[] turns = new Btn[6];

		Scene() {
			super(null);
			setBackground(BACK);
			String[] icons = {"up", "down", "left", "right", "cw", "ccw"};
			char[] axes = {'x', 'x', 'y', 'y', 'z', 'z'};
			int[] ways = {1, -1, -1, 1, 1, -1};
			for (int i = 0; i < 6; i++) {
				char axis = axes[i];
				int way = ways[i];
				turns[i] = new Btn(Look.ROUND, () -> orbit(axis, way)).art(icon(icons[i], 14)).pad(0, 0, 38);
				add(turns[i]);
			}
			MouseAdapter mouse = new MouseAdapter() {
				private Point last;

				@Override
				public void mousePressed(MouseEvent e) {
					last = e.getPoint();
				}

				@Override
				public void mouseReleased(MouseEvent e) {
					last = null;
				}

				@Override
				public void mouseDragged(MouseEvent e) {
					if (last != null && !turning) {
						spin(upward(), (last.x - e.getX())*0.007);
						spin(rightward(), (last.y - e.getY())*0.007);
						repaint();
					}
					last = e.getPoint();
				}

				@Override
				public void mouseWheelMoved(MouseWheelEvent e) {
					distance = Math.max(5, Math.min(16, distance + e.getPreciseWheelRotation()));
					repaint();
				}
			};
			addMouseListener(mouse);
			addMouseMotionListener(mouse);
			addMouseWheelListener(mouse);
		}

		@Override
		public void doLayout() {
			int w = getWidth(), h = getHeight(), s = 38;
			int[][] at = {{(w - s)/2, 8}, {(w - s)/2, h - s - 28}, {8, (h - s)/2}, {w - s - 8, (h - s)/2}, {w - s - 8, h - s - 28}, {8, h - s - 28}};
			for (int i = 0; i < 6; i++) {
				turns[i].setBounds(at[i][0], at[i][1], s, s);
			}
		}

		double[] rightward() {
			return unit(cross(up, out));
		}

		double[] upward() {
			return cross(out, rightward());
		}

		void spin(double[] axis, double a) {
			out = unit(rotate(out, axis, a));
			up = unit(rotate(up, axis, a));
		}

		@Override
		protected void paintComponent(Graphics g0) {
			super.paintComponent(g0);
			Graphics2D g = (Graphics2D)g0.create();
			smooth(g);
			String hint = t("hint");
			g.setColor(MUTED);
			Font f = Type.mono(hint, 11);
			g.setFont(f);
			g.drawString(hint, (getWidth() - g.getFontMetrics().stringWidth(hint))/2, getHeight() - 9);
			paintCube(g, getWidth(), getHeight());
			g.dispose();
		}

		void paintCube(Graphics2D g, int width, int height) {
			double aspect = (double)width/height, half = Math.tan(Math.toRadians(20));
			double zoom = height/2.0/(aspect < 1 ? half*1.12/aspect : half);
			double[] eye = {out[0]*distance, out[1]*distance, out[2]*distance}, r = rightward(), u = upward();
			String base = moving == null ? "U" : moving.substring(0, 1);
			int[] axis = AXIS.get(SLICES.getOrDefault(base, base));
			double[] a = real(axis);
			int layer = moving == null ? 9 : SLICES.containsKey(base) ? 0 : 1;
			// lo strato che gira si ordina guardandolo dal suo punto di vista, cioè con l'occhio ruotato al contrario
			double[] turned = rotate(eye, a, -angle);
			List<int[]> places = new ArrayList<>();
			for (int i = 0; i < 27; i++) {
				places.add(new int[] {i/9 - 1, i/3%3 - 1, i%3 - 1});
			}
			places.remove(13);
			places.sort(Comparator.comparingInt((int[] p) -> -Math.abs(dot(p, axis) - cell(dot(eye, a)))).thenComparingInt(p -> -apart(p, dot(p, axis) == layer ? turned : eye)));
			for (int[] p : places) {
				boolean on = dot(p, axis) == layer;
				double[] c = {p[0]*STEP, p[1]*STEP, p[2]*STEP}, seen = on ? turned : eye;
				for (int[] n : AXIS.values()) {
					double[] d = real(n);
					if (dot(seen, d) - dot(c, d) > BODY) {
						double[] lit = on ? rotate(d, a, angle) : d;
						face(g, c, n, BODY, BODY, DARK, on ? a : null, lit, r, u, zoom, width, height);
						cube.stream().filter(t -> Arrays.equals(t.p, p) && Arrays.equals(t.n, n)).findFirst().ifPresent(t -> face(g, c, n, LIFT, STICKER, STICKERS.get(t.c), on ? a : null, lit, r, u, zoom, width, height));
					}
				}
			}
		}

		private int cell(double x) {
			return (int)Math.max(-1, Math.min(1, Math.round(x/STEP)));
		}

		private int apart(int[] p, double[] from) {
			return IntStream.range(0, 3).map(i -> Math.abs(p[i] - cell(from[i]))).sum();
		}

		private void face(Graphics2D g, double[] c, int[] n, double lift, double half, Color color, double[] axis, double[] lit, double[] r, double[] u, double zoom, int width, int height) {
			double[] s = real(AXIS.get(n[0] != 0 ? "U" : "R")), w = real(AXIS.get(n[2] != 0 ? "U" : "F")), pts = new double[8], base = sum(1, c, lift, real(n), 0, c);
			int[][] corners = {{1, 1}, {1, -1}, {-1, -1}, {-1, 1}};
			for (int i = 0; i < 4; i++) {
				double[] p = sum(1, base, corners[i][0]*half, s, corners[i][1]*half, w);
				p = axis == null ? p : rotate(p, axis, angle);
				double k = zoom/(distance - dot(p, out));
				pts[2*i] = width/2.0 + dot(p, r)*k;
				pts[2*i + 1] = height/2.0 - dot(p, u)*k;
			}
			double light = 0.9 + 0.6*Math.max(0, dot(lit, LIGHT));
			g.setColor(new Color((int)Math.min(255, color.getRed()*light), (int)Math.min(255, color.getGreen()*light), (int)Math.min(255, color.getBlue()*light)));
			g.fill(polygon(pts));
		}
	}

	// ==================== Il gioco ====================

	/** Una cosa da fare a turno: una mossa oppure, se view non è nullo, un cambio di visuale. */
	record Task(String move, boolean counted, int seq, Map<String, String> view, Map<String, String> before, Runnable onStart) {
	}

	/** Una mossa già fatta, con il cubo com'era prima. */
	record Done(String move, List<Tile> cube, int seq, Map<String, String> view) {
	}

	private static final int TURN_MS = 160, GUIDE_MS = 380, VIEW_MS = 220;
	private static final String[] FACES = {"U", "D", "R", "L", "F", "B", "M", "E"};
	private static final String[][] ALGORITHMS = {
		{"algSexy", "R U R' U'"}, {"algSune", "R U R' U R U2 R'"}, {"algAntiSune", "R U2 R' U' R U' R'"}, {"algTPerm", "R U R' U' R' F R2 U' R' U' R U R' F'"},
		{"algCross", "F R U R' U' F'"}, {"algYPerm", "F R U' R' U' R U R' F' R U R' U' R' F R F'"}, {"algAPerm", "R' F R' B2 R F' R' B2 R2"}
	};
	private static final Preferences PREFS = Preferences.userRoot().node("rubikcube");
	private List<Tile> cube = solved(CUBE_COLORS);
	private final Deque<Task> queue = new ArrayDeque<>();
	private final Deque<Done> history = new ArrayDeque<>();
	private final Random random = new Random();
	private boolean busy, turning, scrambling, finished;
	private int game, moves, guideSeq;
	private long started, best, elapsed;
	private Lang lang = Lang.find(PREFS.get("lang", Locale.getDefault().getLanguage()));
	private final Scene scene = new Scene();
	private final Timer clock = new Timer(250, _ -> showStats());
	private Words movesValue, timeValue, bestValue;
	private Btn scrambleButton;
	private final List<Btn> undoButtons = new ArrayList<>(), guideButtons = new ArrayList<>();
	private Flow log;
	private JScrollPane logScroll;
	private Column banner;

	private String t(String key) {
		return lang.get(key);
	}

	/** Porta avanti un'animazione da 0 a 1 finché alive è vero, poi esegue end. */
	private static void animate(double ms, BooleanSupplier alive, DoubleConsumer frame, Runnable end) {
		long begin = System.nanoTime();
		Timer timer = new Timer(8, null);
		timer.addActionListener(_ -> {
			double t = ms < 10 ? 1 : Math.min(1, (System.nanoTime() - begin)/1e6/ms);
			if (!alive.getAsBoolean()) {
				timer.stop();
				return;
			}
			frame.accept(t < 0.5 ? 2*t*t : -1 + (4 - 2*t)*t);
			Toolkit.getDefaultToolkit().sync();
			if (t >= 1) {
				timer.stop();
				end.run();
			}
		});
		timer.setInitialDelay(0);
		timer.start();
	}

	/** Esegue la prossima cosa in coda. */
	private void pump() {
		Task task = queue.poll();
		busy = task != null;
		if (task == null) {
			scrambling = false;
			sync();
			return;
		}
		sync();
		int mine = game;
		if (task.onStart != null) {
			task.onStart.run();
		}
		if (task.view != null) {
			look(task.view, () -> {
				if (mine == game || !queue.isEmpty() && !busy) {
					pump();
				}
			});
			return;
		}
		double full = task.move.endsWith("'") ? Math.PI/2 : -Math.PI/2;
		scene.moving = task.move;
		animate(task.seq > 0 ? GUIDE_MS : TURN_MS, () -> mine == game, u -> {
			scene.angle = full*u;
			scene.repaint();
		}, () -> {
			List<Tile> before = cube;
			cube = turn(cube, task.move);
			still();
			if (task.counted) {
				count(task, before);
			}
			pump();
		});
	}

	private void still() {
		scene.moving = null;
		scene.angle = 0;
		scene.repaint();
	}

	private void count(Task task, List<Tile> before) {
		if (finished) {
			clearGame();
		}
		history.push(new Done(task.move, before, task.seq, task.before));
		moves++;
		if (started == 0) {
			started = System.currentTimeMillis();
			clock.start();
		}
		addTag(task.move);
		showStats();
		sync();
		if (task.seq == 0 || queue.stream().noneMatch(q -> q.seq == task.seq)) {
			checkSolved();
		}
	}

	/** Azzera mosse, tempo e cronologia, senza toccare il cubo. */
	private void clearGame() {
		clock.stop();
		started = 0;
		moves = 0;
		finished = false;
		history.clear();
		refreshLog();
		showStats();
	}

	/** Mette in coda una o più mosse; U2 vale due volte U. */
	private void play(String move, boolean counted) {
		if (move.endsWith("2")) {
			play(move.substring(0, 1), counted);
			play(move.substring(0, 1), counted);
			return;
		}
		queue.add(new Task(move, counted, 0, null, null, null));
		if (!busy) {
			pump();
		}
	}

	private void undo(boolean whole) {
		if (history.isEmpty() || busy) {
			return;
		}
		Done last = history.pop();
		moves--;
		while (whole && last.seq > 0 && !history.isEmpty() && history.peek().seq == last.seq) {
			last = history.pop();
			moves--;
		}
		moves = Math.max(0, moves);
		if (moves == 0) {
			clock.stop();
			started = 0;
		}
		cube = last.cube;
		scene.repaint();
		refreshLog();
		showStats();
		sync();
		if (whole && last.view != null) {
			queue.add(new Task(null, false, 0, last.view, null, null));
			pump();
			showStep(0);
		}
	}

	private void reset() {
		game++;
		queue.clear();
		busy = scrambling = false;
		cube = solved(CUBE_COLORS);
		still();
		hideBanner();
		clearGame();
		sync();
	}

	private void scramble() {
		if (scrambling || busy) {
			return;
		}
		game++;
		hideBanner();
		clearGame();
		scrambling = true;
		String last = "";
		for (int i = 22 + random.nextInt(6); i > 0; i--) {
			String m;
			do {
				m = FACES[random.nextInt(6)];
			} while (m.equals(last));
			last = m;
			play(random.nextBoolean() ? m : m + "'", false);
		}
	}

	private void checkSolved() {
		if (!isSolved(cube)) {
			return;
		}
		clock.stop();
		finished = true;
		long ms = elapsed = System.currentTimeMillis() - started;
		best = best == 0 || ms < best ? ms : best;
		showStats();
		showBanner(moves + " " + t("movesSuffix") + " · " + clockText(ms));
	}

	private static String clockText(long ms) {
		return String.format("%02d:%02d", ms/60000, ms/1000%60);
	}

	// ---------- Punto di vista ----------

	private static String nearest(double[] v, String... banned) {
		return AXIS.keySet().stream().filter(f -> !Arrays.asList(banned).contains(f)).max(Comparator.comparingDouble(f -> dot(v, real(AXIS.get(f))))).get();
	}

	/** Quali facce del cubo sono in alto, di fronte e così via per chi guarda adesso. */
	private Map<String, String> seen() {
		String u = nearest(scene.upward());
		return facing(u, nearest(scene.out, u, OPPOSITE.get(u)));
	}

	private static Map<String, String> facing(String u, String f) {
		String r = nearest(cross(real(AXIS.get(u)), real(AXIS.get(f))));
		return Map.of("U", u, "D", OPPOSITE.get(u), "F", f, "B", OPPOSITE.get(f), "R", r, "L", OPPOSITE.get(r));
	}

	/** Traduce una mossa detta da chi guarda in quella delle facce vere del cubo. */
	private String translate(String move) {
		Map<String, String> map = seen();
		String base = move.substring(0, 1), end = move.substring(1);
		if (map.containsKey(base)) {
			return map.get(base) + end;
		}
		String face = map.get(SLICES.get(base));
		for (Map.Entry<String, String> s : SLICES.entrySet()) {
			if (s.getValue().equals(face)) {
				return s.getKey() + end;
			}
		}
		String other = SLICES.entrySet().stream().filter(s -> s.getValue().equals(OPPOSITE.get(face))).findFirst().get().getKey();
		return opposite(other + end);
	}

	private void orbit(char axis, int way) {
		if (turning) {
			return;
		}
		double[] a = axis == 'x' ? scene.rightward() : axis == 'y' ? scene.up : scene.out, out = scene.out, up = scene.up;
		turning = true;
		animate(VIEW_MS, () -> true, u -> {
			scene.out = rotate(out, a, way*Math.PI/2*u);
			scene.up = rotate(up, a, way*Math.PI/2*u);
			scene.repaint();
		}, () -> {
			turning = false;
			if (!queue.isEmpty() && !busy) {
				pump();
			}
		});
	}

	/** Gira la visuale finché le facce indicate sono in alto e di fronte, per la strada più breve. */
	private void look(Map<String, String> map, Runnable end) {
		if (turning) {
			later(() -> look(map, end));
			return;
		}
		double[] up = real(AXIS.get(map.get("U"))), front = real(AXIS.get(map.get("F"))), right = cross(up, front);
		double[] out1 = sum(Math.cos(0.85), up, Math.sin(0.85)*Math.sin(0.6), right, Math.sin(0.85)*Math.cos(0.6), front);
		double[] out0 = scene.out, r0 = scene.rightward(), u0 = scene.upward(), r1 = unit(cross(up, out1)), u1 = cross(out1, r1);
		double cos = (dot(r0, r1) + dot(u0, u1) + dot(out0, out1) - 1)/2, turn = Math.acos(Math.max(-1, Math.min(1, cos)));
		double[] s = sum(1, cross(r0, r1), 1, cross(u0, u1), 1, cross(out0, out1));
		// a mezzo giro esatto il prodotto vettoriale si annulla: l'asse è a metà strada tra una direzione e la sua immagine
		double[][] middle = {sum(1, r0, 1, r1, 0, r0), sum(1, u0, 1, u1, 0, u0), sum(1, out0, 1, out1, 0, out0)};
		double[] widest = Arrays.stream(middle).max(Comparator.comparingDouble(v -> dot(v, v))).get();
		double[] axis = turn < 1e-6 ? up : unit(turn > Math.PI - 1e-3 ? widest : s);
		turning = true;
		animate(Math.min(500, turn*400), () -> true, u -> {
			scene.out = rotate(out0, axis, turn*u);
			scene.up = rotate(u0, axis, turn*u);
			scene.repaint();
		}, () -> {
			scene.out = out1;
			scene.up = up;
			scene.repaint();
			turning = false;
			end.run();
		});
	}

	private static void later(Runnable r) {
		Timer t = new Timer(40, _ -> r.run());
		t.setRepeats(false);
		t.start();
	}

	private String faceWith(char color) {
		return AXIS.keySet().stream().filter(f -> cube.stream().anyMatch(t -> t.c == color && t.kind() == 1 && Arrays.equals(t.n, AXIS.get(f)))).findFirst().get();
	}

	private void colorUp(char up, char front) {
		if (busy || turning) {
			return;
		}
		Map<String, String> map = seen();
		String u = faceWith(up);
		look(facing(u, map.get("U").equals(u) ? map.get("F") : faceWith(front)), () -> {
			if (!queue.isEmpty() && !busy) {
				pump();
			}
		});
	}

	/** Esegue una sequenza della guida; from è il passo del caso da cui comincia. */
	private void apply(String text, int from) {
		if (busy || scrambling) {
			return;
		}
		if (turning) {
			later(() -> apply(text, from));
			return;
		}
		Map<String, String> first = seen(), map = first;
		int seq = ++guideSeq, step = from;
		String page = section + chosen;
		queue.add(new Task(null, false, 0, first, null, null));
		for (String m : text.split(" ")) {
			int now = ++step;
			Runnable start = () -> {
				if (page.equals(section + chosen)) {
					showStep(now);
				}
			};
			if (m.startsWith("y")) {
				map = facing(map.get("U"), map.get(m.equals("y") ? "R" : m.equals("y2") ? "B" : "L"));
				queue.add(new Task(null, false, 0, map, null, start));
			} else {
				queue.add(new Task(map.get(m.substring(0, 1)) + m.substring(1), true, seq, null, first, start));
			}
		}
		pump();
	}

	// ==================== Finestra ====================

	public RubikCube() {
		super("Rubik");
		setDefaultCloseOperation(EXIT_ON_CLOSE);
		setIconImages(IntStream.of(16, 32, 64, 128).mapToObj(RubikCube::appIcon).toList());
		getContentPane().setBackground(BACK);
		build();
		installKeys();
		Rectangle room = GraphicsEnvironment.getLocalGraphicsEnvironment().getMaximumWindowBounds();
		setSize(Math.min(1280, room.width), Math.min(850, room.height));
		setMinimumSize(new Dimension(960, 560));
		setLocationRelativeTo(null);
		getLayeredPane().addComponentListener(new ComponentAdapter() {
			@Override
			public void componentResized(ComponentEvent e) {
				placeBanner();
			}
		});
	}

	private static Image appIcon(int size) {
		BufferedImage im = new BufferedImage(size, size, BufferedImage.TYPE_INT_ARGB);
		Graphics2D g = im.createGraphics();
		Art.iso(Art.SOLVED, Art.mask("all"), size, false, false).paint(g, 0, 0);
		g.dispose();
		return im;
	}

	/** Ricostruisce i pannelli: si fa all'avvio, al cambio di lingua e quando si apre o chiude la guida. */
	private void build() {
		undoButtons.clear();
		guideButtons.clear();
		setTitle(t("title"));
		JPanel all = new JPanel(new BorderLayout());
		all.setBackground(BACK);
		all.add(header(), BorderLayout.NORTH);
		all.add(side(leftSide(), 1), BorderLayout.WEST);
		all.add(scene);
		all.add(guideOpen ? guidePanel() : side(rightSide(), 0), BorderLayout.EAST);
		setContentPane(all);
		refreshLog();
		showStats();
		sync();
		if (guideOpen) {
			renderGuide(false);
		}
		revalidate();
		repaint();
	}

	private static JComponent side(Column content, int right) {
		content.setBorder(BorderFactory.createEmptyBorder(12, 12, 12, 4));
		JPanel p = new JPanel(new BorderLayout());
		p.setBackground(SURF);
		p.setBorder(BorderFactory.createMatteBorder(0, 1 - right, 0, right, LINE));
		p.add(scroll(content));
		p.setPreferredSize(new Dimension(224, 100));
		return p;
	}

	private JComponent header() {
		String title = t("title");
		Drawing logo = new Drawing(20, 20, g -> {
			g.clip(new RoundRectangle2D.Double(0, 0, 20, 20, 6, 6));
			for (int i = 0; i < 4; i++) {
				g.setColor(LEGEND.get("RBGY".charAt(i)));
				g.fill(new Rectangle2D.Double(i%2*11, i/2*11, 9, 9));
			}
		});
		JPanel left = line(FlowLayout.LEFT, 8, new Picture(logo), new Words(title, Type.title(title, 15), TEXT, false));
		JPanel flags = line(FlowLayout.CENTER, 4);
		for (Lang l : Lang.ALL) {
			Btn b = new Btn(Look.FLAG, () -> setLang(l)).art(flag(l.code)).pad(4, 4, 0).tip(l.name);
			b.mark(l == lang, false);
			flags.add(b);
		}
		movesValue = stat();
		timeValue = stat();
		bestValue = stat();
		JPanel stats = line(FlowLayout.RIGHT, 18, stat(movesValue, "moves"), stat(timeValue, "time"), stat(bestValue, "record"));
		JPanel p = new JPanel(new GridBagLayout());
		p.setBackground(SURF);
		p.setBorder(BorderFactory.createCompoundBorder(BorderFactory.createMatteBorder(0, 0, 1, 0, LINE), BorderFactory.createEmptyBorder(5, 10, 5, 6)));
		GridBagConstraints c = new GridBagConstraints();
		p.add(left, c);
		c.weightx = 1;
		p.add(flags, c);
		c.weightx = 0;
		p.add(stats, c);
		return p;
	}

	/** In maiuscolo; il greco, scritto così, perde gli accenti. */
	private String capitals(String key) {
		String s = t(key).toUpperCase();
		return lang.code.equals("el") ? Normalizer.normalize(s, Normalizer.Form.NFD).replace("\u0301", "") : s;
	}

	private static JPanel line(int align, int gap, Component... all) {
		JPanel p = new JPanel(new FlowLayout(align, gap, 0));
		p.setOpaque(false);
		for (Component c : all) {
			p.add(c);
		}
		return p;
	}

	private static Words stat() {
		return new Words("--:--", Type.mono("0", 16), ACCENT, true);
	}

	private Component stat(Words value, String key) {
		String s = capitals(key);
		JPanel p = new JPanel(new GridLayout(2, 1));
		p.setOpaque(false);
		p.add(value);
		p.add(new Words(s, Type.mono(s, 10), MUTED, true));
		return p;
	}

	private Component heading(String key) {
		String s = capitals(key);
		Column p = new Column(0, new Words(s, Type.mono(s, 10.5f), MUTED, false));
		p.setBorder(BorderFactory.createCompoundBorder(BorderFactory.createMatteBorder(0, 0, 1, 0, LINE), BorderFactory.createEmptyBorder(4, 0, 4, 0)));
		return p;
	}

	private Btn action(Look look, String key, String icon, Runnable r) {
		return new Btn(look, r).art(icon(icon, 13)).text(t(key), Type.mono(t(key), 13)).pad(5, 6, 30);
	}

	private Column leftSide() {
		Grid faces = new Grid(4, 90);
		for (String f : FACES) {
			for (String m : List.of(f, f + "'")) {
				faces.add(new Btn(Look.PLAIN, () -> play(translate(m), true)).text(m, Type.mono(m, 13)).pad(5, 5, 28));
			}
		}
		Grid turns = new Grid(4, 90, action(Look.PLAIN, "left", "left", () -> orbit('y', -1)), action(Look.PLAIN, "right", "right", () -> orbit('y', 1)), action(Look.PLAIN, "up", "up", () -> orbit('x', 1)), action(Look.PLAIN, "down", "down", () -> orbit('x', -1)),
			new Btn(Look.PLAIN, () -> orbit('z', 1)).art(icon("cw", 13)).text("CW", Type.mono("CW", 13)).pad(5, 6, 30), new Btn(Look.PLAIN, () -> orbit('z', -1)).art(icon("ccw", 13)).text("CCW", Type.mono("CCW", 13)).pad(5, 6, 30));
		scrambleButton = action(Look.MAIN, "scramble", "scramble", this::scramble);
		Btn undo = action(Look.PLAIN, "undo", "undo", () -> undo(false));
		undoButtons.add(undo);
		log = new Flow(3, false);
		logScroll = scroll(log);
		logScroll.setPreferredSize(new Dimension(100, 110));
		return new Column(9, heading("faceMoves"), faces, heading("viewRot"), turns, heading("actions"), new Column(4, scrambleButton, action(Look.DANGER, "reset", "reset", this::reset), undo), heading("history"), logScroll);
	}

	private Column rightSide() {
		Column algs = new Column(3), keys = new Column(3), colors = new Column(3);
		for (String[] a : ALGORITHMS) {
			algs.add(new Btn(Look.PLAIN, () -> {
				for (String m : a[1].split(" ")) {
					play(translate(m), true);
				}
			}).text(t(a[0]), Type.bold(t(a[0]), 12)).second(a[1], Type.mono(a[1], 11)).left().pad(8, 3, 0));
		}
		String[][] help = {{"U D R L F B M E", "kbCW"}, {"Shift", "kbInv"}, {t("kbArrows"), "kbRotate"}, {"Z", "kbUndo"}, {"S", "kbScramble"}, {"Enter", "kbReset"}};
		for (String[] h : help) {
			keys.add(new Flow(6, false, tag(h[0]), new Words(t(h[1]), Type.mono(t(h[1]), 11), MUTED, false)));
		}
		String[][] names = {{"colWhite", "U"}, {"colYellow", "D"}, {"colRed", "F"}, {"colOrange", "B"}, {"colBlue", "R"}, {"colGreen", "L"}};
		for (String[] n : names) {
			String s = t(n[0]) + " — " + n[1];
			colors.add(new Row(8, 1, new Picture(swatch(LEGEND.get(CUBE_COLORS.get(n[1])), 13)), new Words(s, Type.mono(s, 11), MUTED, false)));
		}
		String guide = t("guide.guide");
		Btn open = new Btn(Look.MAIN, () -> toggleGuide(true)).art(icon("guide", 14)).text(guide, Type.mono(guide, 13)).pad(5, 6, 32);
		return new Column(7, open, heading("algorithms"), algs, heading("keyboard"), keys, heading("colors"), colors);
	}

	/** Cartellino con una mossa o un tasto. */
	private static Component tag(String s) {
		Words w = new Words(s, Type.mono(s, 11), ACCENT, true);
		Dimension d = w.getPreferredSize();
		Column p = card(0, SURF2, LINE, w);
		p.setBorder(BorderFactory.createEmptyBorder(2, 5, 2, 5));
		p.setPreferredSize(new Dimension(d.width + 10, d.height + 4));
		return p;
	}

	private void addTag(String move) {
		log.add(tag(move));
		log.revalidate();
		log.repaint();
		SwingUtilities.invokeLater(() -> logScroll.getVerticalScrollBar().setValue(Integer.MAX_VALUE));
	}

	private void refreshLog() {
		log.removeAll();
		history.descendingIterator().forEachRemaining(d -> log.add(tag(d.move)));
		log.revalidate();
		log.repaint();
	}

	private void showStats() {
		movesValue.set(String.valueOf(moves));
		timeValue.set(clockText(started == 0 ? 0 : finished ? elapsed : System.currentTimeMillis() - started));
		bestValue.set(best == 0 ? "--:--" : clockText(best));
	}

	/** Accende e spegne i pulsanti secondo quello che si può fare adesso. */
	private void sync() {
		scrambleButton.setEnabled(!scrambling);
		undoButtons.forEach(b -> b.setEnabled(!history.isEmpty()));
		guideButtons.forEach(b -> b.setEnabled(!busy && !scrambling));
		if (guideUndo != null) {
			guideUndo.setEnabled(!history.isEmpty() && !busy);
		}
	}

	private void setLang(Lang l) {
		lang = l;
		PREFS.put("lang", l.code);
		boolean shown = banner != null;
		hideBanner();
		build();
		if (shown) {
			showBanner(moves + " " + t("movesSuffix") + " · " + clockText(elapsed));
		}
	}

	private void installKeys() {
		KeyboardFocusManager.getCurrentKeyboardFocusManager().addKeyEventDispatcher(e -> {
			if (e.getID() != KeyEvent.KEY_PRESSED || !isActive() || e.isControlDown() || e.isAltDown() || e.isMetaDown() || MenuSelectionManager.defaultManager().getSelectedPath().length > 0) {
				return false;
			}
			int k = e.getKeyCode();
			switch (k) {
				case KeyEvent.VK_LEFT -> orbit('y', -1);
				case KeyEvent.VK_RIGHT -> orbit('y', 1);
				case KeyEvent.VK_UP -> orbit('x', 1);
				case KeyEvent.VK_DOWN -> orbit('x', -1);
				case KeyEvent.VK_Z -> undo(false);
				case KeyEvent.VK_S -> scramble();
				case KeyEvent.VK_ENTER -> reset();
				case KeyEvent.VK_ESCAPE -> escape();
				default -> {
					String m = String.valueOf((char)k);
					if (k > 32 && k < 128 && Arrays.asList(FACES).contains(m)) {
						play(translate(e.isShiftDown() ? m + "'" : m), true);
					}
				}
			}
			return true;
		});
	}

	private void escape() {
		if (banner != null) {
			hideBanner();
		} else if (guideOpen) {
			toggleGuide(false);
		}
	}

	// ---------- Cubo risolto ----------

	private void showBanner(String text) {
		hideBanner();
		String title = t("solved"), again = t("newChallenge");
		double[] size = {0.6};
		banner = new Column(12, new Words(title, Type.title(title, 24), TEXT, true), new Words(text, Type.mono(text, 13), MUTED, true), new Btn(Look.MAIN, () -> {
			hideBanner();
			scramble();
		}).text(again, Type.title(again, 14)).pad(8, 9, 38)) {
			private static final long serialVersionUID = 1L;

			@Override
			public void paint(Graphics g0) {
				Graphics2D g = (Graphics2D)g0.create();
				g.translate(getWidth()/2.0, getHeight()/2.0);
				g.scale(size[0], size[0]);
				g.translate(-getWidth()/2.0, -getHeight()/2.0);
				super.paint(g);
				g.dispose();
			}

			@Override
			protected void paintComponent(Graphics g0) {
				Graphics2D g = (Graphics2D)g0.create();
				smooth(g);
				for (int i = 0; i < 20; i++) {
					g.setColor(new Color(124, 106, 255, 7));
					g.fill(new RoundRectangle2D.Double(i, i, getWidth() - 2*i, getHeight() - 2*i, 50, 50));
				}
				RoundRectangle2D r = new RoundRectangle2D.Double(20, 20, getWidth() - 41, getHeight() - 41, 28, 28);
				g.setColor(SURF);
				g.fill(r);
				g.setColor(ACCENT);
				g.draw(r);
				g.dispose();
			}
		};
		banner.setBorder(BorderFactory.createEmptyBorder(42, 46, 42, 46));
		getLayeredPane().add(banner, JLayeredPane.POPUP_LAYER);
		placeBanner();
		Column mine = banner;
		animate(350, () -> banner == mine, u -> {
			// supera di poco la misura finale e torna indietro
			size[0] = 0.6 + 0.4*(1 + 2.7*Math.pow(u - 1, 3) + 1.7*Math.pow(u - 1, 2));
			mine.repaint();
		}, () -> size[0] = 1);
	}

	private void placeBanner() {
		if (banner != null) {
			int w = 360, h = banner.heightFor(w);
			banner.setBounds((getLayeredPane().getWidth() - w)/2, (getLayeredPane().getHeight() - h)/2, w, h);
			banner.doLayout();
		}
	}

	private void hideBanner() {
		if (banner != null) {
			getLayeredPane().remove(banner);
			getLayeredPane().repaint();
			banner = null;
		}
	}

	// ==================== Guida ====================

	private static final List<String> SECTIONS = List.of("find", "intro", "parts", "moves", "l1", "l2", "l3", "cross", "floor", "corners", "edges", "algs"), PHASES = List.of("cross", "floor", "corners", "edges");
	private static final String SOURCE = "https://utenti.quipo.it/base5/cuborubik/cuborubik.htm";
	private boolean guideOpen;
	private String section = "intro";
	private int chosen, step;
	private String[] tokens = {};
	private List<List<Tile>> states = List.of();
	private Column page;
	private JScrollPane pageScroll;
	private Btn guideUndo, picker;
	private Words stepText;
	private Flow stepView;
	private final List<Btn> chips = new ArrayList<>(), controls = new ArrayList<>();
	private Component caseBox;

	/** Un testo della guida, con i valori al posto delle parole tra graffe. */
	private String g(String key, String... values) {
		String s = t("guide." + key);
		for (int i = 0; i < values.length; i += 2) {
			s = s.replace("{" + values[i] + "}", values[i + 1]);
		}
		return s;
	}

	private void toggleGuide(boolean open) {
		guideOpen = open;
		guideUndo = null;
		page = null;
		build();
	}

	private JComponent guidePanel() {
		picker = new Btn(Look.PLAIN, this::pickSection).art(icon("menu", 12)).after().pad(12, 8, 40);
		Btn close = new Btn(Look.PLAIN, () -> toggleGuide(false)).art(icon("close", 14)).pad(14, 8, 40).tip(g("close"));
		Btn white = tool("whiteUp", 'W', () -> colorUp('W', 'R')), yellow = tool("yellowUp", 'Y', () -> colorUp('Y', 'B'));
		guideUndo = new Btn(Look.PLAIN, () -> undo(true)).art(icon("undo", 13)).text(t("undo"), Type.plain(t("undo"), 12.5f)).pad(8, 6, 36);
		guideButtons.addAll(List.of(white, yellow));
		Column top = new Column(8, new Row(7, 0, picker, close), new Flow(7, false, white, yellow, guideUndo));
		top.setBorder(BorderFactory.createCompoundBorder(BorderFactory.createMatteBorder(0, 0, 1, 0, LINE), BorderFactory.createEmptyBorder(9, 11, 9, 11)));
		page = new Column(11);
		page.setBorder(BorderFactory.createEmptyBorder(13, 14, 18, 6));
		pageScroll = scroll(page);
		JPanel p = new JPanel(null) {
			private static final long serialVersionUID = 1L;

			@Override
			public void doLayout() {
				int h = top.heightFor(getWidth() - 1);
				top.setBounds(1, 0, getWidth() - 1, h);
				pageScroll.setBounds(1, h, getWidth() - 1, getHeight() - h);
			}

			@Override
			public Dimension getPreferredSize() {
				return new Dimension(Math.max(360, Math.min(480, (int)(RubikCube.this.getWidth()*0.34))), 100);
			}
		};
		p.setBackground(SURF);
		p.setBorder(BorderFactory.createMatteBorder(0, 1, 0, 0, LINE));
		p.add(top);
		p.add(pageScroll);
		return p;
	}

	private Btn tool(String key, char color, Runnable r) {
		return new Btn(Look.PLAIN, r).art(swatch(LEGEND.get(color), 13)).text(g(key), Type.plain(g(key), 12.5f)).pad(8, 6, 36);
	}

	private String sectionTitle(int i) {
		return (i > 0 ? i + ". " : "★ ") + g("sections." + SECTIONS.get(i));
	}

	private void pickSection() {
		JPopupMenu m = new JPopupMenu();
		for (int i = 0; i < SECTIONS.size(); i++) {
			String id = SECTIONS.get(i), s = sectionTitle(i);
			JMenuItem it = new JMenuItem(s);
			it.setFont(Type.plain(s, 14));
			it.setBorder(BorderFactory.createEmptyBorder(6, 10, 6, 20));
			it.addActionListener(_ -> go(id, 0));
			m.add(it);
		}
		m.setPreferredSize(new Dimension(picker.getWidth(), m.getPreferredSize().height));
		m.show(picker, 0, picker.getHeight() + 2);
	}

	/** Apre una pagina della guida; se è un altro caso della stessa pagina non sposta la vista. */
	private void go(String id, int k) {
		boolean same = id.equals(section);
		section = id;
		chosen = k;
		step = 0;
		renderGuide(!same);
		if (!same && k > 0 && caseBox != null) {
			SwingUtilities.invokeLater(() -> {
				pageScroll.validate();
				pageScroll.getViewport().setViewPosition(new Point(0, Math.max(0, Math.min(caseBox.getY() - 8, page.getHeight() - pageScroll.getViewport().getHeight()))));
			});
		}
	}

	private void renderGuide(boolean fromTop) {
		int i = SECTIONS.indexOf(section);
		guideButtons.subList(2, guideButtons.size()).clear();
		chips.clear();
		controls.clear();
		caseBox = null;
		tokens = Cases.STEPS.containsKey(section) ? Cases.moves(section, chosen).split(" ") : new String[0];
		if (tokens.length > 0) {
			states = new ArrayList<>(List.of(Cases.STARTS.get(section).get(chosen)));
			for (String m : tokens) {
				states.add(turn(states.get(states.size() - 1), m));
			}
		}
		String title = g("sections." + section);
		picker.text(sectionTitle(i), Type.bold(sectionTitle(i), 14.5f));
		page.removeAll();
		page.add(new Words(title, Type.bold(title, 19), TEXT, false));
		switch (section) {
			case "find" -> findPage();
			case "intro" -> introPage();
			case "parts" -> partsPage();
			case "moves" -> movesPage();
			case "l1" -> firstPage();
			case "l2" -> secondPage();
			case "l3" -> thirdPage();
			case "algs" -> algorithmsPage();
			default -> phasePage();
		}
		Component before = i > 0 ? nav(i - 1, "left") : new Column(0), after = i + 1 < SECTIONS.size() ? nav(i + 1, "right").after() : new Column(0);
		Grid nav = new Grid(8, 140, before, after);
		nav.setBorder(BorderFactory.createEmptyBorder(12, 0, 0, 0));
		page.add(nav);
		if (tokens.length > 0) {
			showStep(step);
		}
		sync();
		page.revalidate();
		page.repaint();
		if (fromTop) {
			SwingUtilities.invokeLater(() -> pageScroll.getVerticalScrollBar().setValue(0));
		}
	}

	private Btn nav(int i, String icon) {
		String s = g("sections." + SECTIONS.get(i));
		return new Btn(Look.PLAIN, () -> go(SECTIONS.get(i), 0)).art(icon(icon, 10)).text(s, Type.plain(s, 13)).pad(10, 6, 40);
	}

	// ---------- Pezzi delle pagine ----------

	private static Words para(String s) {
		return new Words(s, Type.plain(s.replaceAll("</?b>", ""), 14.5f), TEXT, false);
	}

	private static Component subtitle(String s) {
		Column c = new Column(0, new Words(s, Type.bold(s, 14.5f), TEXT, false));
		c.setBorder(BorderFactory.createEmptyBorder(6, 0, 0, 0));
		return c;
	}

	private static Component view(Component... all) {
		return new Flow(14, true, all);
	}

	private static Component note(Component... all) {
		return card(8, SURF2, SURF2, all);
	}

	private String describe(String token) {
		return token.startsWith("y") ? g(token.equals("y") ? "cubeCw" : token.equals("y2") ? "cubeHalf" : "cubeCcw") : token + " = " + g("faces." + token.charAt(0)) + ", " + g(token.endsWith("'") ? "ccw" : "cw");
	}

	private Btn applyButton(String moves, int from, boolean small) {
		Btn b = new Btn(Look.APPLY, () -> apply(moves, from)).art(icon("right", 12)).tip(g("apply"));
		b = small ? b.pad(16, 6, 34) : b.text(g("apply"), Type.bold(g("apply"), 14.5f)).pad(12, 8, 44);
		guideButtons.add(b);
		return b;
	}

	/** Le mosse di una sequenza, una per cartellino; from negativo = solo da leggere. */
	private Component chips(String moves, int from) {
		Flow f = new Flow(3, false);
		int n = from;
		for (String m : moves.split(" ")) {
			int now = ++n;
			String label = !m.startsWith("y") ? m : m.equals("y2") ? "180°" : m.equals("y") ? "90°" : "-90°";
			Btn b = new Btn(Look.CHIP, () -> {
				if (from >= 0 && !busy) {
					showStep(now);
				}
			}).art(Art.move(m, 38)).above().text(label, Type.bold(label, 13)).pad(2, 3, 0).tip(describe(m));
			f.add(b);
			if (from >= 0) {
				chips.add(b);
			}
		}
		return f;
	}

	private Component segment(String title, Component right) {
		Words w = new Words(title, Type.bold(title, 13.5f), TEXT, false);
		Column c = new Column(0, right == null ? w : new Row(8, 0, w, right));
		c.setBorder(BorderFactory.createEmptyBorder(5, 0, 0, 0));
		return c;
	}

	private static Component[] drawings(String id, int k, List<Tile> cube, int size) {
		int[] extra = {k == 0 ? 1 : -1, 0, 1};
		Function<Tile, Color> mask = Art.mask(id), paint = t -> id.equals("l2") && Arrays.equals(t.h, extra) ? PAINT.get(t.c) : mask.apply(t);
		Picture iso = new Picture(Art.iso(cube, paint, size, false, !id.equals("l2")));
		return id.equals("l2") ? new Component[] {iso} : new Component[] {iso, new Picture(Art.top(cube, paint, (int)Math.round(size*0.82)))};
	}

	private Btn thumb(String id, int k, boolean active) {
		List<Tile> s = Cases.STARTS.get(id).get(k);
		String name = g("caseN", "n", String.valueOf(k + 1));
		Drawing d = id.equals("l2") ? ((Picture)drawings(id, k, s, 66)[0]).drawing : Art.top(s, Art.mask(id), 66);
		Btn b = new Btn(Look.PLAIN, () -> go(id, k)).art(d).above().text(name, Type.plain(name, 12.5f)).pad(6, 5, 0);
		b.mark(active, false);
		return b;
	}

	private Component thumbs(String id, int active) {
		Flow f = new Flow(6, false);
		for (int k = 0; k < Cases.STEPS.get(id).length; k++) {
			f.add(thumb(id, k, k == active));
		}
		return f;
	}

	private Btn control(String icon, IntSupplier target) {
		Btn b = new Btn(Look.PLAIN, () -> {
			if (!busy) {
				showStep(target.getAsInt());
			}
		}).art(icon(icon, 13)).pad(14, 8, 40);
		controls.add(b);
		return b;
	}

	private void addCase() {
		String id = section, title = g("caseN", "n", String.valueOf(chosen + 1)), names[] = Cases.STEPS.get(id)[chosen].split(" ");
		page.add(subtitle(g("choose")));
		page.add(thumbs(id, chosen));
		caseBox = subtitle(title);
		((JComponent)caseBox).setBorder(BorderFactory.createCompoundBorder(BorderFactory.createMatteBorder(1, 0, 0, 0, LINE), BorderFactory.createEmptyBorder(12, 0, 0, 0)));
		page.add(caseBox);
		page.add(para(g("cases." + id + "." + chosen)));
		stepView = new Flow(14, true);
		page.add(stepView);
		stepText = new Words(" ", Type.plain(g("start") + describe("R") + describe("y"), 13), TEXT, true).least(54);
		page.add(new Row(5, 2, control("start", () -> 0), control("left", () -> step - 1), stepText, control("right", () -> step + 1), control("end", () -> tokens.length)));
		page.add(applyButton(Cases.moves(id, chosen), 0, false));
		int from = 0;
		for (String x : names) {
			String list = Cases.ALG.getOrDefault(x, x);
			page.add(segment(Cases.ALG.containsKey(x) ? g("algo", "x", Cases.NAME.get(x)) : describe(x), names.length > 1 ? applyButton(list, from, true) : null));
			page.add(chips(list, from));
			from += list.split(" ").length;
		}
		int next = Cases.NEXT.containsKey(id) ? Cases.NEXT.get(id)[chosen] : 0;
		if (next > 0) {
			String s = g("goCase", "n", String.valueOf(next));
			page.add(new Flow(0, false, new Btn(Look.PLAIN, () -> go(id, next - 1)).art(icon("next", 12)).after().text(s, Type.plain(s, 14)).pad(13, 6, 40)));
		}
	}

	private void addResult() {
		page.add(subtitle(g("result")));
		page.add(view(section.equals("l2") ? new Component[] {new Picture(Art.iso(Art.SOLVED, Art.mask("l2"), 110, false, false))} : drawings(section, 0, Art.SOLVED, 110)));
	}

	/** Mostra il caso dopo n mosse. */
	private void showStep(int n) {
		if (!guideOpen || tokens.length == 0) {
			return;
		}
		step = Math.max(0, Math.min(tokens.length, n));
		stepView.removeAll();
		for (Component c : drawings(section, chosen, states.get(step), 124)) {
			stepView.add(c);
		}
		stepView.revalidate();
		stepView.repaint();
		stepText.set(step == 0 ? g("start") : g("step", "n", String.valueOf(step), "t", String.valueOf(tokens.length)) + ": " + describe(tokens[step - 1]));
		for (int i = 0; i < chips.size(); i++) {
			chips.get(i).mark(i + 1 == step, i + 1 < step);
		}
		for (int i = 0; i < 4; i++) {
			controls.get(i).setEnabled(i < 2 ? step > 0 : step < tokens.length);
		}
	}

	// ---------- Pagine ----------

	private void findPage() {
		page.add(para(g("find")));
		for (String id : List.of("l2", "cross", "floor", "corners", "edges")) {
			page.add(subtitle(g("sections." + id)));
			page.add(thumbs(id, -1));
		}
	}

	private void introPage() {
		for (int i = 0; i < 3; i++) {
			page.add(para(g("intro." + i, "apply", g("apply"), "whiteUp", g("whiteUp"), "yellowUp", g("yellowUp"), "undo", t("undo"))));
		}
		page.add(new Words(g("source"), Type.plain(g("source"), 12.5f), MUTED, false));
		Words link = new Words(SOURCE, Type.plain(SOURCE, 12.5f), new Color(0xA99DFF), false);
		link.setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
		link.addMouseListener(new MouseAdapter() {
			@Override
			public void mouseClicked(MouseEvent e) {
				try {
					Desktop.getDesktop().browse(URI.create(SOURCE));
				} catch (IOException | UnsupportedOperationException ex) {
					Toolkit.getDefaultToolkit().beep();
				}
			}
		});
		page.add(link);
	}

	private void partsPage() {
		Column names = new Column(3), layers = new Column(5);
		for (String f : "U D L R F B".split(" ")) {
			names.add(para("<b>" + f + "</b> = " + g("faces." + f)));
		}
		Color[] tints = {new Color(0xF3B98A), new Color(0x9FD49A), new Color(0x8FB3E6)};
		String[] keys = {"bottom", "middle", "top"};
		for (int y = 1; y >= -1; y--) {
			Words w = para(g("parts." + keys[y + 1]));
			layers.add(new Row(8, 1, new Picture(swatch(tints[y + 1], 13)), w));
		}
		names.setPreferredSize(new Dimension(130, 1));
		layers.setPreferredSize(new Dimension(190, 1));
		page.add(para(g("parts.faces")));
		page.add(view(new Picture(Art.faceNames()), names));
		page.add(para(g("parts.layers")));
		page.add(view(new Picture(Art.iso(Art.SOLVED, t -> tints[t.p[1] + 1], 110, false, false)), layers));
		page.add(para(g("parts.pieces")));
		String[] pieces = {"centre", "edge", "corner"};
		for (int k = 1; k <= 3; k++) {
			int kind = k;
			page.add(new Row(11, 1, new Picture(Art.iso(Art.SOLVED, t -> t.kind() == kind ? PAINT.get(t.c) : LOW, 76, false, false)), para(g("parts." + pieces[k - 1]))));
		}
		page.add(para(g("parts.colours")));
		page.add(view(new Picture(Art.net())));
	}

	private void movesPage() {
		Grid all = new Grid(6, 86);
		for (String f : "L R U D F B".split(" ")) {
			for (String m : List.of(f, f + "'")) {
				String about = g("faces." + f) + ", " + g(m.endsWith("'") ? "ccw" : "cw");
				Btn b = new Btn(Look.PLAIN, () -> apply(m, 0)).art(Art.move(m, 60)).above().text(m, Type.bold(m, 16)).second(about, Type.plain(about, 12)).pad(4, 6, 0);
				guideButtons.add(b);
				all.add(b);
			}
		}
		IntStream.range(0, 3).forEach(i -> page.add(para(g("moves." + i))));
		page.add(all);
	}

	private void firstPage() {
		page.add(para(g("l1.0")));
		page.add(para(g("l1.1")));
		page.add(view(new Picture(Art.iso(Art.SOLVED, Art.mask("whiteCross"), 130, true, false))));
		page.add(para(g("l1.2")));
		page.add(view(new Picture(Art.iso(Art.SOLVED, Art.mask("l1"), 130, true, false))));
		page.add(note(para(g("l1.3"))));
	}

	private void secondPage() {
		page.add(para(g("l2.0")));
		page.add(view(new Picture(Art.iso(Art.SOLVED, Art.mask("l1"), 110, false, false))));
		page.add(para(g("l2.1")));
		page.add(note(para(g("l2.2"))));
		addCase();
		page.add(subtitle(g("l2.3")));
		page.add(para(g("l2.4")));
		addResult();
	}

	private void thirdPage() {
		Grid all = new Grid(8, 130);
		for (int i = 0; i < 4; i++) {
			String id = PHASES.get(i), s = (i + 1) + ". " + g("sections." + id);
			all.add(new Btn(Look.PLAIN, () -> go(id, 0)).art(Art.top(id.equals("corners") ? Cases.STARTS.get(id).get(0) : Art.SOLVED, Art.mask(id), 76)).above().text(s, Type.plain(s, 12.5f)).pad(6, 6, 0));
		}
		page.add(para(g("l3.0")));
		page.add(all);
		page.add(para(g("l3.1")));
	}

	private void phasePage() {
		boolean corners = section.equals("corners");
		page.add(para(g(corners ? "corners.0" : section)));
		addCase();
		if (corners) {
			page.add(note(para(g("corners.1")), para(g("corners.2"))));
		}
		addResult();
	}

	private void algorithmsPage() {
		String[][] groups = {{"l2", "A", "simA"}, {"cross", "B"}, {"floor", "C", "simC"}, {"corners", "D", "simD"}};
		page.add(para(g("algs")));
		for (String[] all : groups) {
			page.add(subtitle(g("sections." + all[0]) + (all[0].equals("floor") ? " · " + g("sections.edges") : "")));
			for (int i = 1; i < all.length; i++) {
				page.add(segment(g("algo", "x", Cases.NAME.get(all[i])), null));
				page.add(chips(Cases.ALG.get(all[i]), -1));
				page.add(applyButton(Cases.ALG.get(all[i]), 0, false));
			}
		}
	}

	// ==================== Avvio ====================

	public static void main(String[] args) {
		if (!System.getProperty("os.name").startsWith("Windows")) {
			System.setProperty("awt.useSystemAAFontSettings", "on");
		}
		SwingUtilities.invokeLater(() -> {
			Object[][] colors = {{"PopupMenu.background", SURF}, {"MenuItem.background", SURF}, {"MenuItem.foreground", TEXT}, {"MenuItem.selectionBackground", APPLY}, {"MenuItem.selectionForeground", Color.WHITE}, {"ToolTip.background", SURF2}, {"ToolTip.foreground", TEXT}};
			for (Object[] c : colors) {
				UIManager.put(c[0], new javax.swing.plaf.ColorUIResource((Color)c[1]));
			}
			UIManager.put("MenuItem.borderPainted", false);
			UIManager.put("PopupMenu.border", BorderFactory.createLineBorder(LINE));
			UIManager.put("ToolTip.border", BorderFactory.createCompoundBorder(BorderFactory.createLineBorder(LINE), BorderFactory.createEmptyBorder(3, 6, 3, 6)));
			UIManager.put("ToolTip.font", new Font(Font.DIALOG, Font.PLAIN, 12));
			new RubikCube().setVisible(true);
		});
	}

	// ==================== Testi ====================

	/** Una lingua: ogni riga è "chiave = testo". I testi della guida cominciano con "guide.". */
	static final class Lang {
		final String code, name;
		private final Map<String, String> words = new HashMap<>();

		private Lang(String code, String name, String text) {
			this.code = code;
			this.name = name;
			text.lines().forEach(l -> words.put(l.substring(0, l.indexOf(" = ")), l.substring(l.indexOf(" = ") + 3)));
		}

		String get(String key) {
			return words.getOrDefault(key, key);
		}

		static Lang find(String code) {
			return Arrays.stream(ALL).filter(l -> l.code.equals(code)).findFirst().orElse(ALL[0]);
		}

		static final Lang[] ALL = {
			new Lang("en", "English", """
				title = Rubik's Cube 3D
				moves = Moves
				time = Time
				record = Record
				faceMoves = Face Moves
				viewRot = View Rotation
				actions = Actions
				left = Left
				right = Right
				up = Up
				down = Down
				scramble = Scramble
				reset = Reset
				undo = Undo
				history = History
				algorithms = Algorithms
				keyboard = Keyboard
				colors = Colors
				algSexy = Sexy Move
				algSune = Sune
				algAntiSune = Anti-Sune
				algTPerm = T-Perm
				algCross = OLL Cross
				algYPerm = Y-Perm
				algAPerm = A-Perm
				kbCW = CW move
				kbInv = + key inv.
				kbArrows = Arrows
				kbRotate = rotate view
				kbUndo = undo
				kbScramble = scramble
				kbReset = reset
				colWhite = White
				colYellow = Yellow
				colRed = Red
				colOrange = Orange
				colBlue = Blue
				colGreen = Green
				colWhiteLong = White — U (top)
				colYellowLong = Yellow — D (bottom)
				colRedLong = Red — F (front)
				colOrangeLong = Orange — B (back)
				colBlueLong = Blue — R (right)
				colGreenLong = Green — L (left)
				hint = Drag to rotate · Scroll to zoom
				solved = Solved!
				newChallenge = New Challenge
				movesSuffix = moves
				guide.guide = Guide
				guide.apply = Apply to the cube
				guide.choose = Choose the case
				guide.caseN = Case {n}
				guide.algo = Algorithm {x}
				guide.step = Step {n} of {t}
				guide.start = Starting position
				guide.goCase = Go to case {n}
				guide.result = Result
				guide.whiteUp = White on top
				guide.yellowUp = Yellow on top
				guide.close = Close
				guide.cubeCw = turn the whole cube 90° clockwise
				guide.cubeCcw = turn the whole cube 90° anticlockwise
				guide.cubeHalf = turn the whole cube 180°
				guide.cw = clockwise
				guide.ccw = anticlockwise
				guide.faces.U = up
				guide.faces.D = down
				guide.faces.L = left
				guide.faces.R = right
				guide.faces.F = front
				guide.faces.B = back
				guide.sections.find = Find your case
				guide.sections.intro = Introduction
				guide.sections.parts = Parts and colours
				guide.sections.moves = The moves
				guide.sections.l1 = First layer
				guide.sections.l2 = Second layer
				guide.sections.l3 = Third layer
				guide.sections.cross = Yellow cross
				guide.sections.floor = Yellow face
				guide.sections.corners = Placing the corners
				guide.sections.edges = Placing the edges
				guide.sections.algs = Algorithm summary
				guide.find = Hold the cube with yellow on top and press the drawing that looks like it. In the third layer phases the cube is seen from above: the front face is at the bottom of the drawing.
				guide.intro.0 = This guide solves the cube layer by layer: first the white one, then the middle one, finally the yellow one. It is not the shortest method, but it needs only a few short sequences of moves.
				guide.intro.1 = Find the case that looks like your cube and press “{apply}”: the sequence is carried out on the 3D cube, starting from the way you see it at that moment (U is the face on top, F the one in front of you).
				guide.intro.2 = “{whiteUp}” and “{yellowUp}” put the cube back in the position of the drawings. “{undo}” in this panel cancels the whole last sequence.
				guide.source = Layer method by David Singmaster (“Notes on Rubik's Magic Cube”, 1980), from the guide by Gianfranco Bo, BASE Cinque:
				guide.parts.faces = The six faces are named after their position as you look at the cube:
				guide.parts.layers = The cube has three layers:
				guide.parts.top = top layer
				guide.parts.middle = middle layer
				guide.parts.bottom = bottom layer
				guide.parts.pieces = It is made of three kinds of pieces:
				guide.parts.centre = The 6 <b>centres</b> have one colour. They never change place and tell you the colour of each face.
				guide.parts.edge = The 12 <b>edges</b> have two colours. They can move, but they always remain edges.
				guide.parts.corner = The 8 <b>corners</b> have three colours. They can move, but they always remain corners.
				guide.parts.colours = White is opposite yellow, blue is opposite green, red is opposite orange.
				guide.moves.0 = A <b>move</b> is a quarter turn (90°) of one face around its centre.
				guide.moves.1 = A letter alone, such as <b>R</b>, means clockwise. A letter with an apostrophe, such as <b>R'</b>, means anticlockwise. The direction is always the one you see when you look at that face from outside the cube.
				guide.moves.2 = Press a move to see it on the cube.
				guide.l1.0 = Start from the white layer, which can be solved by intuition. Keep white on top.
				guide.l1.1 = First make a cross with the white centre and its four edges. The other colour of each edge must match the centre of the side face.
				guide.l1.2 = Then put the four white corners in place to complete the layer.
				guide.l1.3 = In the drawings, the grey squares can be any colour.
				guide.l2.0 = Turn the cube over: white is now at the bottom and yellow on top. From here on, no sequence may spoil the first layer.
				guide.l2.1 = Turn the top face until you are in one of the two cases, then apply its algorithm. Repeat up to four times, turning the whole cube, because there are at most four edges to place.
				guide.l2.2 = During an algorithm turn only the faces. Never change the position of the whole cube, unless the sequence says so.
				guide.l2.3 = If an edge is in the second layer, but in the wrong place
				guide.l2.4 = First place all the edges that are in the top layer. Then use algorithm A or sim(A) to put any edge of the top layer where the wrong one is: the wrong one moves to the top layer, ready to be placed properly.
				guide.l3.0 = From now on only the third layer may change. There are four phases:
				guide.l3.1 = Each case has two drawings: the cube in perspective and the view from above, with the upper row of the four side faces around it (front at the bottom). The yellow dots mark yellow squares that the perspective hides.
				guide.cross = Look only at the centre and the four edges of the top face: the corners do not matter. Turn the whole cube until you find one of the three cases. If the cross is already there, go to the next phase.
				guide.floor = Now the corners: the whole top face must become yellow. Turn the whole cube until you find your case. Cases 1 and 2 need a single algorithm; the others turn into one of those two after the first algorithm C.
				guide.corners.0 = The top face is yellow, but its pieces may be in the wrong places. Start with the corners: a corner is in place when its side colours match the centres of the two side faces it touches. Turn the whole cube until you recognise a case.
				guide.corners.1 = If turning only the U face puts all four corners in place, turn it and go on to the edges.
				guide.corners.2 = If you do not recognise any case, however you turn the whole cube and the U face, apply algorithm D once from any position, then turn U until only one corner is in place: you are in case 1 or 2.
				guide.edges = Last phase: only the edges of the top layer are left. An edge is in place when its side colour matches the centre of that face. Turn the whole cube until you recognise a case.
				guide.algs = All the algorithms of the guide, with yellow on top. sim(A) is the mirror image of A, and so on for the others.
				guide.cases.l2.0 = The edge to place is in the top layer, above the front face, and must go between the front and right faces.
				guide.cases.l2.1 = Mirror image of case 1: the edge must go between the front and left faces.
				guide.cases.cross.0 = Only the centre is yellow. Algorithm B takes you to case 2.
				guide.cases.cross.1 = A yellow line runs from left to right. Algorithm B, followed by a 180° turn of the whole cube, takes you to case 3.
				guide.cases.cross.2 = A yellow “L” is formed by the centre and the back and left edges. Algorithm B completes the cross.
				guide.cases.floor.0 = Three corners to turn: only the front left one has yellow on top.
				guide.cases.floor.1 = Mirror image of case 1: only the front right corner has yellow on top.
				guide.cases.floor.2 = Two corners to turn: the two front ones show yellow towards you.
				guide.cases.floor.3 = Two corners to turn, both on the left: one shows yellow to the front, the other to the back.
				guide.cases.floor.4 = Two opposite corners to turn: only front right and back left have yellow on top.
				guide.cases.floor.5 = Four corners to turn: the left ones show yellow to the left, the right ones to the right.
				guide.cases.floor.6 = Four corners to turn: the back ones show yellow to the back, the front left one to the left, the front right one to the right.
				guide.cases.corners.0 = The front left corner is in place. Seen from above, the other three must move round clockwise.
				guide.cases.corners.1 = Mirror image of case 1: the front right corner is in place and the other three must move round anticlockwise.
				guide.cases.corners.2 = Two corners on the same side are swapped (here the left side). Make the move U', up to three times if needed, and turn the whole cube: you will find case 1 or 2.
				guide.cases.corners.3 = No corner is in place: the front ones belong at the back and the back ones at the front.
				guide.cases.edges.0 = The back edge is in place. Seen from above, the other three must move round clockwise.
				guide.cases.edges.1 = Mirror image of case 1: the back edge is in place and the other three must move round anticlockwise.
				guide.cases.edges.2 = No edge is in place. Apply the sequence of case 1: one edge will then be in place. Turn the whole cube until that edge is at the back: you are in case 1 or 2.
				"""),
			new Lang("it", "Italiano", """
				title = Cubo di Rubik 3D
				moves = Mosse
				time = Tempo
				record = Record
				faceMoves = Mosse facce
				viewRot = Rotazione vista
				actions = Azioni
				left = Sin
				right = Dex
				up = Su
				down = Giu
				scramble = Mescola
				reset = Reset
				undo = Annulla
				history = Cronologia
				algorithms = Algoritmi
				keyboard = Tastiera
				colors = Colori
				algSexy = Mossa sexy
				algSune = Sune
				algAntiSune = Anti-Sune
				algTPerm = Permutazione T
				algCross = Croce OLL
				algYPerm = Permutazione Y
				algAPerm = Permutazione A
				kbCW = mossa CW
				kbInv = +tasto inv.
				kbArrows = Frecce
				kbRotate = ruota vista
				kbUndo = annulla
				kbScramble = mescola
				kbReset = reset
				colWhite = Bianco
				colYellow = Giallo
				colRed = Rosso
				colOrange = Arancio
				colBlue = Blu
				colGreen = Verde
				colWhiteLong = Bianco — U (alto)
				colYellowLong = Giallo — D (basso)
				colRedLong = Rosso — F (fronte)
				colOrangeLong = Arancio — B (retro)
				colBlueLong = Blu — R (destra)
				colGreenLong = Verde — L (sinistra)
				hint = Trascina per ruotare · Scroll per zoom
				solved = Risolto!
				newChallenge = Nuova sfida
				movesSuffix = mosse
				guide.guide = Guida
				guide.apply = Applica al cubo
				guide.choose = Scegli il caso
				guide.caseN = {n}° caso
				guide.algo = Algoritmo {x}
				guide.step = Passo {n} di {t}
				guide.start = Situazione iniziale
				guide.goCase = Vai al {n}° caso
				guide.result = Risultato
				guide.whiteUp = Bianco in alto
				guide.yellowUp = Giallo in alto
				guide.close = Chiudi
				guide.cubeCw = ruotate tutto il cubo di 90° in senso orario
				guide.cubeCcw = ruotate tutto il cubo di 90° in senso antiorario
				guide.cubeHalf = ruotate tutto il cubo di 180°
				guide.cw = orario
				guide.ccw = antiorario
				guide.faces.U = alto
				guide.faces.D = basso
				guide.faces.L = sinistra
				guide.faces.R = destra
				guide.faces.F = fronte
				guide.faces.B = retro
				guide.sections.find = Trova il tuo caso
				guide.sections.intro = Introduzione
				guide.sections.parts = Pezzi e colori
				guide.sections.moves = Le mosse
				guide.sections.l1 = Il primo strato
				guide.sections.l2 = Il secondo strato
				guide.sections.l3 = Il terzo strato
				guide.sections.cross = La croce gialla
				guide.sections.floor = Il pavimento giallo
				guide.sections.corners = Mettere a posto gli angoli
				guide.sections.edges = Mettere a posto gli spigoli
				guide.sections.algs = Riepilogo algoritmi
				guide.find = Tenete il cubo con il giallo in alto e premete il disegno che gli somiglia. Per le fasi del terzo strato il cubo è visto dall'alto: la faccia di fronte è in basso nel disegno.
				guide.intro.0 = Questa guida risolve il cubo a strati: prima quello bianco, poi quello in mezzo, infine quello giallo. Non è il metodo più breve, ma bastano poche sequenze di mosse corte.
				guide.intro.1 = Trovate il caso che somiglia al vostro cubo e premete “{apply}”: la sequenza viene eseguita sul cubo 3D, a partire da come lo vedete in quel momento (U è la faccia in alto, F quella di fronte a voi).
				guide.intro.2 = “{whiteUp}” e “{yellowUp}” rimettono il cubo nella posizione dei disegni. “{undo}” in questo pannello annulla tutta l'ultima sequenza.
				guide.source = Metodo a strati di David Singmaster (“Notes on Rubik's Magic Cube”, 1980), dalla guida di Gianfranco Bo, BASE Cinque:
				guide.parts.faces = Le sei facce prendono il nome dalla loro posizione mentre guardate il cubo:
				guide.parts.layers = Il cubo ha tre strati:
				guide.parts.top = strato in alto
				guide.parts.middle = strato in mezzo
				guide.parts.bottom = strato in basso
				guide.parts.pieces = È formato da tre tipi di pezzi:
				guide.parts.centre = I 6 <b>centri</b> hanno un solo colore. Non cambiano mai posto e indicano il colore di ogni faccia.
				guide.parts.edge = I 12 <b>spigoli</b> hanno due colori. Possono spostarsi, ma restano sempre spigoli.
				guide.parts.corner = Gli 8 <b>angoli</b> hanno tre colori. Possono spostarsi, ma restano sempre angoli.
				guide.parts.colours = Il bianco è opposto al giallo, il blu al verde, il rosso all'arancione.
				guide.moves.0 = Una <b>mossa</b> è la rotazione di una faccia di un quarto di giro (90°) attorno al suo centro.
				guide.moves.1 = La lettera da sola, ad esempio <b>R</b>, indica il senso orario. La lettera con l'apostrofo, ad esempio <b>R'</b>, indica il senso antiorario. Il verso è sempre quello che si vede guardando la faccia dall'esterno del cubo.
				guide.moves.2 = Premete una mossa per vederla sul cubo.
				guide.l1.0 = Cominciate dallo strato bianco, che si può risolvere “a naso”. Tenete il bianco in alto.
				guide.l1.1 = Fate prima una croce con il centro bianco e i suoi quattro spigoli. L'altro colore di ogni spigolo deve essere uguale al centro della faccia laterale.
				guide.l1.2 = Poi completate lo strato mettendo a posto i quattro angoli bianchi.
				guide.l1.3 = Nei disegni i quadratini grigi possono essere di qualunque colore.
				guide.l2.0 = Capovolgete il cubo: ora il bianco è in basso e il giallo in alto. D'ora in avanti nessuna sequenza deve rovinare il primo strato.
				guide.l2.1 = Ruotate la faccia in alto fino a trovarvi in uno dei due casi, poi applicate il suo algoritmo. Ripetete al massimo quattro volte, rigirando tutto il cubo, perché gli spigoli da mettere a posto sono al più quattro.
				guide.l2.2 = Durante un algoritmo ruotate solo le facce. Non cambiate mai la posizione di tutto il cubo, a meno che non lo dica la sequenza.
				guide.l2.3 = Se uno spigolo è nel secondo strato, ma nel posto sbagliato
				guide.l2.4 = Sistemate prima tutti gli spigoli che si trovano nello strato in alto. Poi usate l'algoritmo A o sim(A) per mettere uno spigolo qualunque dello strato in alto al posto di quello sbagliato: quello sbagliato passa nello strato in alto, pronto per essere sistemato.
				guide.l3.0 = Da qui in poi può cambiare soltanto il terzo strato. Le fasi sono quattro:
				guide.l3.1 = Ogni caso ha due disegni: il cubo in prospettiva e la vista dall'alto, con intorno la fila superiore delle quattro facce laterali (in basso quella di fronte). I bollini gialli indicano le caselle gialle che la prospettiva nasconde.
				guide.cross = Guardate solo il centro e i quattro spigoli della faccia in alto: gli angoli non contano. Rigirate tutto il cubo finché non trovate uno dei tre casi. Se la croce c'è già, passate alla fase successiva.
				guide.floor = Ora gli angoli: tutta la faccia in alto deve diventare gialla. Rigirate tutto il cubo finché non trovate il vostro caso. Per il 1° e il 2° basta un algoritmo; gli altri diventano uno di questi due dopo il primo algoritmo C.
				guide.corners.0 = La faccia in alto è gialla, ma i suoi pezzi possono essere nel posto sbagliato. Cominciate dagli angoli: un angolo è a posto quando i suoi colori laterali sono uguali ai centri delle due facce laterali che tocca. Rigirate tutto il cubo finché non riconoscete un caso.
				guide.corners.1 = Se ruotando soltanto la faccia U tutti e quattro gli angoli vanno a posto, ruotatela e passate agli spigoli.
				guide.corners.2 = Se, comunque giriate tutto il cubo e la faccia U, non riconoscete nessun caso, applicate una volta l'algoritmo D da qualunque posizione, poi ruotate U finché un solo angolo è a posto: siete nel 1° o nel 2° caso.
				guide.edges = Ultima fase: restano solo gli spigoli dello strato in alto. Uno spigolo è a posto quando il suo colore laterale è uguale al centro di quella faccia. Rigirate tutto il cubo finché non riconoscete un caso.
				guide.algs = Tutti gli algoritmi della guida, con il giallo in alto. sim(A) è l'algoritmo A visto allo specchio, e così per gli altri.
				guide.cases.l2.0 = Lo spigolo da sistemare è nello strato in alto, sopra la faccia di fronte, e deve andare tra la faccia di fronte e quella di destra.
				guide.cases.l2.1 = È il 1° caso visto allo specchio: lo spigolo deve andare tra la faccia di fronte e quella di sinistra.
				guide.cases.cross.0 = È giallo solo il centro. L'algoritmo B vi porta nel 2° caso.
				guide.cases.cross.1 = Una linea gialla va da sinistra a destra. L'algoritmo B, seguito da una rotazione di 180° di tutto il cubo, vi porta nel 3° caso.
				guide.cases.cross.2 = Una “L” gialla è formata dal centro e dagli spigoli di retro e di sinistra. L'algoritmo B completa la croce.
				guide.cases.floor.0 = Tre angoli da girare: solo quello davanti a sinistra ha il giallo in alto.
				guide.cases.floor.1 = È il 1° caso visto allo specchio: solo l'angolo davanti a destra ha il giallo in alto.
				guide.cases.floor.2 = Due angoli da girare: i due davanti hanno il giallo rivolto verso di voi.
				guide.cases.floor.3 = Due angoli da girare, entrambi a sinistra: uno ha il giallo rivolto in avanti, l'altro verso il retro.
				guide.cases.floor.4 = Due angoli opposti da girare: hanno il giallo in alto solo quello davanti a destra e quello dietro a sinistra.
				guide.cases.floor.5 = Quattro angoli da girare: quelli di sinistra hanno il giallo rivolto a sinistra, quelli di destra a destra.
				guide.cases.floor.6 = Quattro angoli da girare: quelli dietro hanno il giallo rivolto verso il retro, quello davanti a sinistra verso sinistra, quello davanti a destra verso destra.
				guide.cases.corners.0 = L'angolo davanti a sinistra è a posto. Visti dall'alto, gli altri tre devono scambiarsi in senso orario.
				guide.cases.corners.1 = È il 1° caso visto allo specchio: l'angolo davanti a destra è a posto e gli altri tre devono scambiarsi in senso antiorario.
				guide.cases.corners.2 = Due angoli dello stesso lato sono scambiati tra loro (qui il lato sinistro). Eseguite la mossa U', se serve fino a tre volte, e rigirate tutto il cubo: troverete il 1° o il 2° caso.
				guide.cases.corners.3 = Nessun angolo è a posto: quelli davanti vanno dietro e quelli dietro vanno davanti.
				guide.cases.edges.0 = Lo spigolo dietro è a posto. Visti dall'alto, gli altri tre devono scambiarsi in senso orario.
				guide.cases.edges.1 = È il 1° caso visto allo specchio: lo spigolo dietro è a posto e gli altri tre devono scambiarsi in senso antiorario.
				guide.cases.edges.2 = Nessuno spigolo è a posto. Applicate la sequenza del 1° caso: dopo, uno spigolo sarà a posto. Rigirate tutto il cubo finché quello spigolo è dietro: siete nel 1° o nel 2° caso.
				"""),
			new Lang("fr", "Français", """
				title = Cube Rubik 3D
				moves = Coups
				time = Temps
				record = Record
				faceMoves = Mouvements
				viewRot = Rotation vue
				actions = Actions
				left = Gauche
				right = Droite
				up = Haut
				down = Bas
				scramble = Mélanger
				reset = Réinit.
				undo = Annuler
				history = Historique
				algorithms = Algorithmes
				keyboard = Clavier
				colors = Couleurs
				algSexy = Mouvement sexy
				algSune = Sune
				algAntiSune = Anti-Sune
				algTPerm = Permutation T
				algCross = Croix OLL
				algYPerm = Permutation Y
				algAPerm = Permutation A
				kbCW = coup CW
				kbInv = +touche inv.
				kbArrows = Flèches
				kbRotate = tourner vue
				kbUndo = annuler
				kbScramble = mélanger
				kbReset = réinit.
				colWhite = Blanc
				colYellow = Jaune
				colRed = Rouge
				colOrange = Orange
				colBlue = Bleu
				colGreen = Vert
				colWhiteLong = Blanc — U (haut)
				colYellowLong = Jaune — D (bas)
				colRedLong = Rouge — F (devant)
				colOrangeLong = Orange — B (derrière)
				colBlueLong = Bleu — R (droite)
				colGreenLong = Vert — L (gauche)
				hint = Glisser pour tourner · Molette pour zoomer
				solved = Résolu!
				newChallenge = Nouveau défi
				movesSuffix = coups
				guide.guide = Guide
				guide.apply = Appliquer au cube
				guide.choose = Choisissez le cas
				guide.caseN = Cas {n}
				guide.algo = Algorithme {x}
				guide.step = Étape {n} sur {t}
				guide.start = Position de départ
				guide.goCase = Aller au cas {n}
				guide.result = Résultat
				guide.whiteUp = Blanc en haut
				guide.yellowUp = Jaune en haut
				guide.close = Fermer
				guide.cubeCw = tournez tout le cube de 90° dans le sens horaire
				guide.cubeCcw = tournez tout le cube de 90° dans le sens antihoraire
				guide.cubeHalf = tournez tout le cube de 180°
				guide.cw = horaire
				guide.ccw = antihoraire
				guide.faces.U = haut
				guide.faces.D = bas
				guide.faces.L = gauche
				guide.faces.R = droite
				guide.faces.F = devant
				guide.faces.B = derrière
				guide.sections.find = Trouver votre cas
				guide.sections.intro = Introduction
				guide.sections.parts = Pièces et couleurs
				guide.sections.moves = Les mouvements
				guide.sections.l1 = La première couche
				guide.sections.l2 = La deuxième couche
				guide.sections.l3 = La troisième couche
				guide.sections.cross = La croix jaune
				guide.sections.floor = La face jaune
				guide.sections.corners = Placer les coins
				guide.sections.edges = Placer les arêtes
				guide.sections.algs = Résumé des algorithmes
				guide.find = Tenez le cube avec le jaune en haut et appuyez sur le dessin qui lui ressemble. Pour les phases de la troisième couche, le cube est vu d'en haut : la face de devant est en bas du dessin.
				guide.intro.0 = Ce guide résout le cube couche par couche : d'abord la blanche, puis celle du milieu, enfin la jaune. Ce n'est pas la méthode la plus courte, mais quelques séquences brèves suffisent.
				guide.intro.1 = Trouvez le cas qui ressemble à votre cube et appuyez sur « {apply} » : la séquence est exécutée sur le cube 3D, à partir de la façon dont vous le voyez à ce moment-là (U est la face du haut, F celle qui est devant vous).
				guide.intro.2 = « {whiteUp} » et « {yellowUp} » remettent le cube dans la position des dessins. « {undo} » dans ce panneau annule toute la dernière séquence.
				guide.source = Méthode par couches de David Singmaster (« Notes on Rubik's Magic Cube », 1980), d'après le guide de Gianfranco Bo, BASE Cinque :
				guide.parts.faces = Les six faces portent le nom de leur position quand vous regardez le cube :
				guide.parts.layers = Le cube a trois couches :
				guide.parts.top = couche du haut
				guide.parts.middle = couche du milieu
				guide.parts.bottom = couche du bas
				guide.parts.pieces = Il est formé de trois types de pièces :
				guide.parts.centre = Les 6 <b>centres</b> ont une seule couleur. Ils ne changent jamais de place et indiquent la couleur de chaque face.
				guide.parts.edge = Les 12 <b>arêtes</b> ont deux couleurs. Elles peuvent se déplacer, mais restent toujours des arêtes.
				guide.parts.corner = Les 8 <b>coins</b> ont trois couleurs. Ils peuvent se déplacer, mais restent toujours des coins.
				guide.parts.colours = Le blanc est opposé au jaune, le bleu au vert, le rouge à l'orange.
				guide.moves.0 = Un <b>mouvement</b> est la rotation d'une face d'un quart de tour (90°) autour de son centre.
				guide.moves.1 = Une lettre seule, par exemple <b>R</b>, indique le sens horaire. Une lettre avec une apostrophe, par exemple <b>R'</b>, indique le sens antihoraire. Le sens est toujours celui que l'on voit en regardant la face depuis l'extérieur du cube.
				guide.moves.2 = Appuyez sur un mouvement pour le voir sur le cube.
				guide.l1.0 = Commencez par la couche blanche, qui se résout à l'intuition. Gardez le blanc en haut.
				guide.l1.1 = Faites d'abord une croix avec le centre blanc et ses quatre arêtes. L'autre couleur de chaque arête doit correspondre au centre de la face latérale.
				guide.l1.2 = Complétez ensuite la couche en plaçant les quatre coins blancs.
				guide.l1.3 = Dans les dessins, les cases grises peuvent être de n'importe quelle couleur.
				guide.l2.0 = Retournez le cube : le blanc est maintenant en bas et le jaune en haut. À partir d'ici, aucune séquence ne doit abîmer la première couche.
				guide.l2.1 = Tournez la face du haut jusqu'à vous trouver dans l'un des deux cas, puis appliquez son algorithme. Répétez au maximum quatre fois, en tournant tout le cube, car il y a au plus quatre arêtes à placer.
				guide.l2.2 = Pendant un algorithme, ne tournez que les faces. Ne changez jamais la position de tout le cube, sauf si la séquence l'indique.
				guide.l2.3 = Si une arête est dans la deuxième couche, mais au mauvais endroit
				guide.l2.4 = Placez d'abord toutes les arêtes qui se trouvent dans la couche du haut. Utilisez ensuite l'algorithme A ou sim(A) pour mettre une arête quelconque de la couche du haut à la place de la mauvaise : celle-ci passe dans la couche du haut, prête à être bien placée.
				guide.l3.0 = À partir de maintenant, seule la troisième couche peut changer. Il y a quatre phases :
				guide.l3.1 = Chaque cas a deux dessins : le cube en perspective et la vue d'en haut, entourée de la rangée supérieure des quatre faces latérales (devant en bas). Les points jaunes indiquent les cases jaunes que la perspective cache.
				guide.cross = Regardez seulement le centre et les quatre arêtes de la face du haut : les coins ne comptent pas. Tournez tout le cube jusqu'à trouver l'un des trois cas. Si la croix est déjà faite, passez à la phase suivante.
				guide.floor = Maintenant les coins : toute la face du haut doit devenir jaune. Tournez tout le cube jusqu'à trouver votre cas. Les cas 1 et 2 demandent un seul algorithme ; les autres deviennent l'un de ces deux après le premier algorithme C.
				guide.corners.0 = La face du haut est jaune, mais ses pièces peuvent être mal placées. Commencez par les coins : un coin est en place quand ses couleurs latérales correspondent aux centres des deux faces latérales qu'il touche. Tournez tout le cube jusqu'à reconnaître un cas.
				guide.corners.1 = Si en tournant seulement la face U les quatre coins se mettent en place, tournez-la et passez aux arêtes.
				guide.corners.2 = Si, même en tournant tout le cube et la face U, vous ne reconnaissez aucun cas, appliquez une fois l'algorithme D depuis n'importe quelle position, puis tournez U jusqu'à ce qu'un seul coin soit en place : vous êtes dans le cas 1 ou 2.
				guide.edges = Dernière phase : il ne reste que les arêtes de la couche du haut. Une arête est en place quand sa couleur latérale correspond au centre de cette face. Tournez tout le cube jusqu'à reconnaître un cas.
				guide.algs = Tous les algorithmes du guide, avec le jaune en haut. sim(A) est l'algorithme A vu dans un miroir, et ainsi de suite pour les autres.
				guide.cases.l2.0 = L'arête à placer est dans la couche du haut, au-dessus de la face de devant, et doit aller entre la face de devant et celle de droite.
				guide.cases.l2.1 = C'est le cas 1 vu dans un miroir : l'arête doit aller entre la face de devant et celle de gauche.
				guide.cases.cross.0 = Seul le centre est jaune. L'algorithme B vous mène au cas 2.
				guide.cases.cross.1 = Une ligne jaune va de gauche à droite. L'algorithme B, suivi d'une rotation de 180° de tout le cube, vous mène au cas 3.
				guide.cases.cross.2 = Un « L » jaune est formé par le centre et les arêtes de derrière et de gauche. L'algorithme B complète la croix.
				guide.cases.floor.0 = Trois coins à tourner : seul celui de devant à gauche a le jaune en haut.
				guide.cases.floor.1 = C'est le cas 1 vu dans un miroir : seul le coin de devant à droite a le jaune en haut.
				guide.cases.floor.2 = Deux coins à tourner : les deux de devant montrent le jaune vers vous.
				guide.cases.floor.3 = Deux coins à tourner, tous deux à gauche : l'un montre le jaune vers l'avant, l'autre vers l'arrière.
				guide.cases.floor.4 = Deux coins opposés à tourner : seuls celui de devant à droite et celui de derrière à gauche ont le jaune en haut.
				guide.cases.floor.5 = Quatre coins à tourner : ceux de gauche montrent le jaune à gauche, ceux de droite à droite.
				guide.cases.floor.6 = Quatre coins à tourner : ceux de derrière montrent le jaune vers l'arrière, celui de devant à gauche vers la gauche, celui de devant à droite vers la droite.
				guide.cases.corners.0 = Le coin de devant à gauche est en place. Vus d'en haut, les trois autres doivent s'échanger dans le sens horaire.
				guide.cases.corners.1 = C'est le cas 1 vu dans un miroir : le coin de devant à droite est en place et les trois autres doivent s'échanger dans le sens antihoraire.
				guide.cases.corners.2 = Deux coins du même côté sont échangés entre eux (ici le côté gauche). Faites le mouvement U', jusqu'à trois fois si nécessaire, et tournez tout le cube : vous trouverez le cas 1 ou 2.
				guide.cases.corners.3 = Aucun coin n'est en place : ceux de devant vont derrière et ceux de derrière vont devant.
				guide.cases.edges.0 = L'arête de derrière est en place. Vues d'en haut, les trois autres doivent s'échanger dans le sens horaire.
				guide.cases.edges.1 = C'est le cas 1 vu dans un miroir : l'arête de derrière est en place et les trois autres doivent s'échanger dans le sens antihoraire.
				guide.cases.edges.2 = Aucune arête n'est en place. Appliquez la séquence du cas 1 : une arête sera alors en place. Tournez tout le cube jusqu'à ce qu'elle soit derrière : vous êtes dans le cas 1 ou 2.
				"""),
			new Lang("es", "Español", """
				title = Cubo de Rubik 3D
				moves = Movim.
				time = Tiempo
				record = Récord
				faceMoves = Movimientos
				viewRot = Rotar vista
				actions = Acciones
				left = Izq.
				right = Der.
				up = Arriba
				down = Abajo
				scramble = Mezclar
				reset = Reset
				undo = Deshacer
				history = Historial
				algorithms = Algoritmos
				keyboard = Teclado
				colors = Colores
				algSexy = Movimiento sexy
				algSune = Sune
				algAntiSune = Anti-Sune
				algTPerm = Permutación T
				algCross = Cruz OLL
				algYPerm = Permutación Y
				algAPerm = Permutación A
				kbCW = mov. CW
				kbInv = +tecla inv.
				kbArrows = Flechas
				kbRotate = rotar vista
				kbUndo = deshacer
				kbScramble = mezclar
				kbReset = reset
				colWhite = Blanco
				colYellow = Amarillo
				colRed = Rojo
				colOrange = Naranja
				colBlue = Azul
				colGreen = Verde
				colWhiteLong = Blanco — U (arriba)
				colYellowLong = Amarillo — D (abajo)
				colRedLong = Rojo — F (frente)
				colOrangeLong = Naranja — B (atrás)
				colBlueLong = Azul — R (derecha)
				colGreenLong = Verde — L (izquierda)
				hint = Arrastrar para rotar · Scroll para zoom
				solved = ¡Resuelto!
				newChallenge = Nuevo reto
				movesSuffix = movimientos
				guide.guide = Guía
				guide.apply = Aplicar al cubo
				guide.choose = Elegid el caso
				guide.caseN = Caso {n}
				guide.algo = Algoritmo {x}
				guide.step = Paso {n} de {t}
				guide.start = Posición inicial
				guide.goCase = Ir al caso {n}
				guide.result = Resultado
				guide.whiteUp = Blanco arriba
				guide.yellowUp = Amarillo arriba
				guide.close = Cerrar
				guide.cubeCw = girad todo el cubo 90° en sentido horario
				guide.cubeCcw = girad todo el cubo 90° en sentido antihorario
				guide.cubeHalf = girad todo el cubo 180°
				guide.cw = horario
				guide.ccw = antihorario
				guide.faces.U = arriba
				guide.faces.D = abajo
				guide.faces.L = izquierda
				guide.faces.R = derecha
				guide.faces.F = frente
				guide.faces.B = atrás
				guide.sections.find = Encuentra tu caso
				guide.sections.intro = Introducción
				guide.sections.parts = Piezas y colores
				guide.sections.moves = Los movimientos
				guide.sections.l1 = La primera capa
				guide.sections.l2 = La segunda capa
				guide.sections.l3 = La tercera capa
				guide.sections.cross = La cruz amarilla
				guide.sections.floor = La cara amarilla
				guide.sections.corners = Colocar las esquinas
				guide.sections.edges = Colocar las aristas
				guide.sections.algs = Resumen de algoritmos
				guide.find = Sujetad el cubo con el amarillo arriba y pulsad el dibujo que se le parezca. En las fases de la tercera capa el cubo se ve desde arriba: la cara del frente está en la parte baja del dibujo.
				guide.intro.0 = Esta guía resuelve el cubo por capas: primero la blanca, luego la del medio y al final la amarilla. No es el método más corto, pero bastan unas pocas secuencias breves.
				guide.intro.1 = Encontrad el caso que se parezca a vuestro cubo y pulsad «{apply}»: la secuencia se ejecuta en el cubo 3D, a partir de como lo veis en ese momento (U es la cara de arriba, F la que tenéis delante).
				guide.intro.2 = «{whiteUp}» y «{yellowUp}» devuelven el cubo a la posición de los dibujos. «{undo}» en este panel anula toda la última secuencia.
				guide.source = Método por capas de David Singmaster («Notes on Rubik's Magic Cube», 1980), de la guía de Gianfranco Bo, BASE Cinque:
				guide.parts.faces = Las seis caras reciben el nombre de su posición cuando miráis el cubo:
				guide.parts.layers = El cubo tiene tres capas:
				guide.parts.top = capa superior
				guide.parts.middle = capa del medio
				guide.parts.bottom = capa inferior
				guide.parts.pieces = Está formado por tres tipos de piezas:
				guide.parts.centre = Los 6 <b>centros</b> tienen un solo color. Nunca cambian de sitio e indican el color de cada cara.
				guide.parts.edge = Las 12 <b>aristas</b> tienen dos colores. Pueden moverse, pero siempre siguen siendo aristas.
				guide.parts.corner = Las 8 <b>esquinas</b> tienen tres colores. Pueden moverse, pero siempre siguen siendo esquinas.
				guide.parts.colours = El blanco es opuesto al amarillo, el azul al verde y el rojo al naranja.
				guide.moves.0 = Un <b>movimiento</b> es el giro de una cara un cuarto de vuelta (90°) alrededor de su centro.
				guide.moves.1 = Una letra sola, por ejemplo <b>R</b>, indica el sentido horario. Una letra con apóstrofo, por ejemplo <b>R'</b>, indica el sentido antihorario. El sentido es siempre el que se ve mirando esa cara desde fuera del cubo.
				guide.moves.2 = Pulsad un movimiento para verlo en el cubo.
				guide.l1.0 = Empezad por la capa blanca, que se puede resolver por intuición. Mantened el blanco arriba.
				guide.l1.1 = Haced primero una cruz con el centro blanco y sus cuatro aristas. El otro color de cada arista debe coincidir con el centro de la cara lateral.
				guide.l1.2 = Después completad la capa colocando las cuatro esquinas blancas.
				guide.l1.3 = En los dibujos, las casillas grises pueden ser de cualquier color.
				guide.l2.0 = Dad la vuelta al cubo: ahora el blanco está abajo y el amarillo arriba. De aquí en adelante ninguna secuencia debe estropear la primera capa.
				guide.l2.1 = Girad la cara de arriba hasta encontraros en uno de los dos casos y aplicad su algoritmo. Repetid como máximo cuatro veces, girando todo el cubo, porque hay como mucho cuatro aristas que colocar.
				guide.l2.2 = Durante un algoritmo girad solo las caras. No cambiéis nunca la posición de todo el cubo, salvo que lo diga la secuencia.
				guide.l2.3 = Si una arista está en la segunda capa, pero en el sitio equivocado
				guide.l2.4 = Colocad primero todas las aristas que estén en la capa superior. Luego usad el algoritmo A o sim(A) para poner una arista cualquiera de la capa superior en el lugar de la equivocada: esta pasa a la capa superior, lista para colocarla bien.
				guide.l3.0 = A partir de ahora solo puede cambiar la tercera capa. Hay cuatro fases:
				guide.l3.1 = Cada caso tiene dos dibujos: el cubo en perspectiva y la vista desde arriba, rodeada por la fila superior de las cuatro caras laterales (el frente, abajo). Los puntos amarillos indican las casillas amarillas que la perspectiva oculta.
				guide.cross = Mirad solo el centro y las cuatro aristas de la cara de arriba: las esquinas no cuentan. Girad todo el cubo hasta encontrar uno de los tres casos. Si la cruz ya está hecha, pasad a la fase siguiente.
				guide.floor = Ahora las esquinas: toda la cara de arriba debe quedar amarilla. Girad todo el cubo hasta encontrar vuestro caso. Los casos 1 y 2 necesitan un solo algoritmo; los demás se convierten en uno de esos dos tras el primer algoritmo C.
				guide.corners.0 = La cara de arriba es amarilla, pero sus piezas pueden estar en el sitio equivocado. Empezad por las esquinas: una esquina está en su sitio cuando sus colores laterales coinciden con los centros de las dos caras laterales que toca. Girad todo el cubo hasta reconocer un caso.
				guide.corners.1 = Si girando solo la cara U las cuatro esquinas quedan en su sitio, giradla y pasad a las aristas.
				guide.corners.2 = Si, por más que giréis todo el cubo y la cara U, no reconocéis ningún caso, aplicad una vez el algoritmo D desde cualquier posición y girad U hasta que solo una esquina esté en su sitio: estáis en el caso 1 o 2.
				guide.edges = Última fase: solo quedan las aristas de la capa superior. Una arista está en su sitio cuando su color lateral coincide con el centro de esa cara. Girad todo el cubo hasta reconocer un caso.
				guide.algs = Todos los algoritmos de la guía, con el amarillo arriba. sim(A) es el algoritmo A visto en un espejo, y así con los demás.
				guide.cases.l2.0 = La arista que hay que colocar está en la capa superior, encima de la cara del frente, y debe ir entre la cara del frente y la de la derecha.
				guide.cases.l2.1 = Es el caso 1 visto en un espejo: la arista debe ir entre la cara del frente y la de la izquierda.
				guide.cases.cross.0 = Solo el centro es amarillo. El algoritmo B os lleva al caso 2.
				guide.cases.cross.1 = Una línea amarilla va de izquierda a derecha. El algoritmo B, seguido de un giro de 180° de todo el cubo, os lleva al caso 3.
				guide.cases.cross.2 = Una «L» amarilla está formada por el centro y las aristas de atrás y de la izquierda. El algoritmo B completa la cruz.
				guide.cases.floor.0 = Tres esquinas por girar: solo la de delante a la izquierda tiene el amarillo arriba.
				guide.cases.floor.1 = Es el caso 1 visto en un espejo: solo la esquina de delante a la derecha tiene el amarillo arriba.
				guide.cases.floor.2 = Dos esquinas por girar: las dos de delante muestran el amarillo hacia vosotros.
				guide.cases.floor.3 = Dos esquinas por girar, ambas a la izquierda: una muestra el amarillo hacia delante y la otra hacia atrás.
				guide.cases.floor.4 = Dos esquinas opuestas por girar: solo la de delante a la derecha y la de atrás a la izquierda tienen el amarillo arriba.
				guide.cases.floor.5 = Cuatro esquinas por girar: las de la izquierda muestran el amarillo a la izquierda, las de la derecha a la derecha.
				guide.cases.floor.6 = Cuatro esquinas por girar: las de atrás muestran el amarillo hacia atrás, la de delante a la izquierda hacia la izquierda y la de delante a la derecha hacia la derecha.
				guide.cases.corners.0 = La esquina de delante a la izquierda está en su sitio. Vistas desde arriba, las otras tres deben intercambiarse en sentido horario.
				guide.cases.corners.1 = Es el caso 1 visto en un espejo: la esquina de delante a la derecha está en su sitio y las otras tres deben intercambiarse en sentido antihorario.
				guide.cases.corners.2 = Dos esquinas del mismo lado están intercambiadas (aquí el lado izquierdo). Haced el movimiento U', hasta tres veces si hace falta, y girad todo el cubo: encontraréis el caso 1 o 2.
				guide.cases.corners.3 = Ninguna esquina está en su sitio: las de delante van atrás y las de atrás van delante.
				guide.cases.edges.0 = La arista de atrás está en su sitio. Vistas desde arriba, las otras tres deben intercambiarse en sentido horario.
				guide.cases.edges.1 = Es el caso 1 visto en un espejo: la arista de atrás está en su sitio y las otras tres deben intercambiarse en sentido antihorario.
				guide.cases.edges.2 = Ninguna arista está en su sitio. Aplicad la secuencia del caso 1: después una arista estará en su sitio. Girad todo el cubo hasta que esa arista esté atrás: estáis en el caso 1 o 2.
				"""),
			new Lang("de", "Deutsch", """
				title = Rubik's Würfel 3D
				moves = Züge
				time = Zeit
				record = Rekord
				faceMoves = Flächenzüge
				viewRot = Ansicht drehen
				actions = Aktionen
				left = Links
				right = Rechts
				up = Oben
				down = Unten
				scramble = Mischen
				reset = Reset
				undo = Rückg.
				history = Verlauf
				algorithms = Algorithmen
				keyboard = Tastatur
				colors = Farben
				algSexy = Sexy-Zug
				algSune = Sune
				algAntiSune = Anti-Sune
				algTPerm = T-Permutation
				algCross = OLL-Kreuz
				algYPerm = Y-Permutation
				algAPerm = A-Permutation
				kbCW = Zug CW
				kbInv = +Taste inv.
				kbArrows = Pfeile
				kbRotate = Ansicht drehen
				kbUndo = rückg.
				kbScramble = mischen
				kbReset = reset
				colWhite = Weiß
				colYellow = Gelb
				colRed = Rot
				colOrange = Orange
				colBlue = Blau
				colGreen = Grün
				colWhiteLong = Weiß — U (oben)
				colYellowLong = Gelb — D (unten)
				colRedLong = Rot — F (vorne)
				colOrangeLong = Orange — B (hinten)
				colBlueLong = Blau — R (rechts)
				colGreenLong = Grün — L (links)
				hint = Ziehen zum Drehen · Scrollen zum Zoomen
				solved = Gelöst!
				newChallenge = Neue Herausforderung
				movesSuffix = Züge
				guide.guide = Anleitung
				guide.apply = Am Würfel ausführen
				guide.choose = Fall auswählen
				guide.caseN = Fall {n}
				guide.algo = Algorithmus {x}
				guide.step = Schritt {n} von {t}
				guide.start = Ausgangsstellung
				guide.goCase = Weiter zu Fall {n}
				guide.result = Ergebnis
				guide.whiteUp = Weiß oben
				guide.yellowUp = Gelb oben
				guide.close = Schließen
				guide.cubeCw = den ganzen Würfel um 90° im Uhrzeigersinn drehen
				guide.cubeCcw = den ganzen Würfel um 90° gegen den Uhrzeigersinn drehen
				guide.cubeHalf = den ganzen Würfel um 180° drehen
				guide.cw = im Uhrzeigersinn
				guide.ccw = gegen den Uhrzeigersinn
				guide.faces.U = oben
				guide.faces.D = unten
				guide.faces.L = links
				guide.faces.R = rechts
				guide.faces.F = vorne
				guide.faces.B = hinten
				guide.sections.find = Finde deinen Fall
				guide.sections.intro = Einführung
				guide.sections.parts = Teile und Farben
				guide.sections.moves = Die Züge
				guide.sections.l1 = Erste Ebene
				guide.sections.l2 = Zweite Ebene
				guide.sections.l3 = Dritte Ebene
				guide.sections.cross = Das gelbe Kreuz
				guide.sections.floor = Die gelbe Fläche
				guide.sections.corners = Ecken einsetzen
				guide.sections.edges = Kanten einsetzen
				guide.sections.algs = Übersicht der Algorithmen
				guide.find = Haltet den Würfel mit Gelb nach oben und drückt auf die Zeichnung, die ihm ähnelt. In den Phasen der dritten Ebene sieht man den Würfel von oben: Die Vorderseite liegt in der Zeichnung unten.
				guide.intro.0 = Diese Anleitung löst den Würfel Ebene für Ebene: zuerst die weiße, dann die mittlere, zuletzt die gelbe. Es ist nicht der kürzeste Weg, aber wenige kurze Zugfolgen genügen.
				guide.intro.1 = Sucht den Fall, der eurem Würfel ähnelt, und drückt „{apply}“: Die Zugfolge wird am 3D-Würfel ausgeführt, ausgehend davon, wie ihr ihn in diesem Moment seht (U ist die obere Seite, F die Seite vor euch).
				guide.intro.2 = „{whiteUp}“ und „{yellowUp}“ bringen den Würfel wieder in die Lage der Zeichnungen. „{undo}“ in diesem Bereich nimmt die ganze letzte Zugfolge zurück.
				guide.source = Ebenenmethode von David Singmaster („Notes on Rubik's Magic Cube“, 1980), nach der Anleitung von Gianfranco Bo, BASE Cinque:
				guide.parts.faces = Die sechs Seiten heißen nach ihrer Lage, so wie ihr den Würfel anschaut:
				guide.parts.layers = Der Würfel hat drei Ebenen:
				guide.parts.top = obere Ebene
				guide.parts.middle = mittlere Ebene
				guide.parts.bottom = untere Ebene
				guide.parts.pieces = Er besteht aus drei Arten von Teilen:
				guide.parts.centre = Die 6 <b>Mittelsteine</b> haben eine Farbe. Sie wechseln nie den Platz und zeigen die Farbe jeder Seite an.
				guide.parts.edge = Die 12 <b>Kanten</b> haben zwei Farben. Sie können wandern, bleiben aber immer Kanten.
				guide.parts.corner = Die 8 <b>Ecken</b> haben drei Farben. Sie können wandern, bleiben aber immer Ecken.
				guide.parts.colours = Weiß liegt gegenüber von Gelb, Blau gegenüber von Grün, Rot gegenüber von Orange.
				guide.moves.0 = Ein <b>Zug</b> ist die Vierteldrehung (90°) einer Seite um ihre Mitte.
				guide.moves.1 = Ein Buchstabe allein, etwa <b>R</b>, bedeutet im Uhrzeigersinn. Ein Buchstabe mit Apostroph, etwa <b>R'</b>, bedeutet gegen den Uhrzeigersinn. Gemeint ist immer die Richtung, die man sieht, wenn man von außen auf diese Seite schaut.
				guide.moves.2 = Drückt auf einen Zug, um ihn am Würfel zu sehen.
				guide.l1.0 = Beginnt mit der weißen Ebene, die sich nach Gefühl lösen lässt. Haltet Weiß oben.
				guide.l1.1 = Macht zuerst ein Kreuz aus dem weißen Mittelstein und seinen vier Kanten. Die andere Farbe jeder Kante muss zum Mittelstein der Seitenfläche passen.
				guide.l1.2 = Setzt dann die vier weißen Ecken ein, um die Ebene zu vollenden.
				guide.l1.3 = In den Zeichnungen können die grauen Felder jede Farbe haben.
				guide.l2.0 = Dreht den Würfel um: Weiß ist jetzt unten und Gelb oben. Von nun an darf keine Zugfolge die erste Ebene zerstören.
				guide.l2.1 = Dreht die obere Seite, bis einer der beiden Fälle vorliegt, und führt dann den passenden Algorithmus aus. Wiederholt das höchstens viermal und dreht dabei den ganzen Würfel, denn es sind höchstens vier Kanten einzusetzen.
				guide.l2.2 = Dreht während eines Algorithmus nur die Seiten. Ändert nie die Lage des ganzen Würfels, außer die Zugfolge verlangt es.
				guide.l2.3 = Wenn eine Kante in der zweiten Ebene am falschen Platz sitzt
				guide.l2.4 = Setzt zuerst alle Kanten ein, die in der oberen Ebene liegen. Bringt dann mit Algorithmus A oder sim(A) irgendeine Kante der oberen Ebene an die Stelle der falschen: Die falsche wandert in die obere Ebene und kann richtig eingesetzt werden.
				guide.l3.0 = Ab jetzt darf sich nur noch die dritte Ebene ändern. Es gibt vier Phasen:
				guide.l3.1 = Jeder Fall hat zwei Zeichnungen: den Würfel in Perspektive und die Ansicht von oben, umgeben von der oberen Reihe der vier Seitenflächen (vorne ist unten). Die gelben Punkte zeigen gelbe Felder, die in der Perspektive verdeckt sind.
				guide.cross = Achtet nur auf den Mittelstein und die vier Kanten der oberen Seite: Die Ecken spielen keine Rolle. Dreht den ganzen Würfel, bis ihr einen der drei Fälle findet. Ist das Kreuz schon da, geht zur nächsten Phase.
				guide.floor = Nun die Ecken: Die ganze obere Seite muss gelb werden. Dreht den ganzen Würfel, bis ihr euren Fall findet. Für Fall 1 und 2 genügt ein Algorithmus; die anderen werden nach dem ersten Algorithmus C zu einem dieser beiden.
				guide.corners.0 = Die obere Seite ist gelb, aber ihre Teile können am falschen Platz sein. Beginnt mit den Ecken: Eine Ecke sitzt richtig, wenn ihre seitlichen Farben zu den Mittelsteinen der beiden Seitenflächen passen, die sie berührt. Dreht den ganzen Würfel, bis ihr einen Fall erkennt.
				guide.corners.1 = Wenn allein durch Drehen der Seite U alle vier Ecken richtig sitzen, dreht sie und geht zu den Kanten über.
				guide.corners.2 = Wenn ihr auch durch Drehen des ganzen Würfels und der Seite U keinen Fall erkennt, führt einmal Algorithmus D aus einer beliebigen Lage aus und dreht dann U, bis nur eine Ecke richtig sitzt: Das ist Fall 1 oder 2.
				guide.edges = Letzte Phase: Es fehlen nur noch die Kanten der oberen Ebene. Eine Kante sitzt richtig, wenn ihre seitliche Farbe zum Mittelstein dieser Seite passt. Dreht den ganzen Würfel, bis ihr einen Fall erkennt.
				guide.algs = Alle Algorithmen der Anleitung, mit Gelb oben. sim(A) ist das Spiegelbild von A, und ebenso bei den anderen.
				guide.cases.l2.0 = Die Kante liegt in der oberen Ebene über der Vorderseite und muss zwischen die vordere und die rechte Seite.
				guide.cases.l2.1 = Spiegelbild von Fall 1: Die Kante muss zwischen die vordere und die linke Seite.
				guide.cases.cross.0 = Nur der Mittelstein ist gelb. Algorithmus B führt zu Fall 2.
				guide.cases.cross.1 = Eine gelbe Linie läuft von links nach rechts. Algorithmus B und danach eine 180°-Drehung des ganzen Würfels führen zu Fall 3.
				guide.cases.cross.2 = Ein gelbes „L“ besteht aus dem Mittelstein und den Kanten hinten und links. Algorithmus B vollendet das Kreuz.
				guide.cases.floor.0 = Drei Ecken sind zu drehen: Nur die Ecke vorne links hat Gelb oben.
				guide.cases.floor.1 = Spiegelbild von Fall 1: Nur die Ecke vorne rechts hat Gelb oben.
				guide.cases.floor.2 = Zwei Ecken sind zu drehen: Die beiden vorderen zeigen Gelb zu euch.
				guide.cases.floor.3 = Zwei Ecken sind zu drehen, beide links: Eine zeigt Gelb nach vorne, die andere nach hinten.
				guide.cases.floor.4 = Zwei gegenüberliegende Ecken sind zu drehen: Nur vorne rechts und hinten links ist Gelb oben.
				guide.cases.floor.5 = Vier Ecken sind zu drehen: Die linken zeigen Gelb nach links, die rechten nach rechts.
				guide.cases.floor.6 = Vier Ecken sind zu drehen: Die hinteren zeigen Gelb nach hinten, die vordere linke nach links, die vordere rechte nach rechts.
				guide.cases.corners.0 = Die Ecke vorne links sitzt richtig. Von oben gesehen müssen die anderen drei im Uhrzeigersinn wandern.
				guide.cases.corners.1 = Spiegelbild von Fall 1: Die Ecke vorne rechts sitzt richtig, die anderen drei müssen gegen den Uhrzeigersinn wandern.
				guide.cases.corners.2 = Zwei Ecken derselben Seite sind vertauscht (hier die linke Seite). Macht den Zug U', wenn nötig bis zu dreimal, und dreht den ganzen Würfel: Ihr findet Fall 1 oder 2.
				guide.cases.corners.3 = Keine Ecke sitzt richtig: Die vorderen gehören nach hinten und die hinteren nach vorne.
				guide.cases.edges.0 = Die hintere Kante sitzt richtig. Von oben gesehen müssen die anderen drei im Uhrzeigersinn wandern.
				guide.cases.edges.1 = Spiegelbild von Fall 1: Die hintere Kante sitzt richtig, die anderen drei müssen gegen den Uhrzeigersinn wandern.
				guide.cases.edges.2 = Keine Kante sitzt richtig. Führt die Zugfolge von Fall 1 aus: Danach sitzt eine Kante richtig. Dreht den ganzen Würfel, bis diese Kante hinten ist: Das ist Fall 1 oder 2.
				"""),
			new Lang("pt", "Português", """
				title = Cubo de Rubik 3D
				moves = Movim.
				time = Tempo
				record = Recorde
				faceMoves = Movimentos
				viewRot = Rodar vista
				actions = Ações
				left = Esq.
				right = Dir.
				up = Cima
				down = Baixo
				scramble = Baralhar
				reset = Reset
				undo = Desfazer
				history = Histórico
				algorithms = Algoritmos
				keyboard = Teclado
				colors = Cores
				algSexy = Movimento sexy
				algSune = Sune
				algAntiSune = Anti-Sune
				algTPerm = Permutação T
				algCross = Cruz OLL
				algYPerm = Permutação Y
				algAPerm = Permutação A
				kbCW = mov. CW
				kbInv = +tecla inv.
				kbArrows = Setas
				kbRotate = rodar vista
				kbUndo = desfazer
				kbScramble = baralhar
				kbReset = reset
				colWhite = Branco
				colYellow = Amarelo
				colRed = Vermelho
				colOrange = Laranja
				colBlue = Azul
				colGreen = Verde
				colWhiteLong = Branco — U (topo)
				colYellowLong = Amarelo — D (baixo)
				colRedLong = Vermelho — F (frente)
				colOrangeLong = Laranja — B (trás)
				colBlueLong = Azul — R (direita)
				colGreenLong = Verde — L (esquerda)
				hint = Arrastar para rodar · Scroll para zoom
				solved = Resolvido!
				newChallenge = Novo desafio
				movesSuffix = movimentos
				guide.guide = Guia
				guide.apply = Aplicar ao cubo
				guide.choose = Escolham o caso
				guide.caseN = Caso {n}
				guide.algo = Algoritmo {x}
				guide.step = Passo {n} de {t}
				guide.start = Posição inicial
				guide.goCase = Ir para o caso {n}
				guide.result = Resultado
				guide.whiteUp = Branco em cima
				guide.yellowUp = Amarelo em cima
				guide.close = Fechar
				guide.cubeCw = rodem todo o cubo 90° no sentido horário
				guide.cubeCcw = rodem todo o cubo 90° no sentido anti-horário
				guide.cubeHalf = rodem todo o cubo 180°
				guide.cw = horário
				guide.ccw = anti-horário
				guide.faces.U = cima
				guide.faces.D = baixo
				guide.faces.L = esquerda
				guide.faces.R = direita
				guide.faces.F = frente
				guide.faces.B = trás
				guide.sections.find = Encontra o teu caso
				guide.sections.intro = Introdução
				guide.sections.parts = Peças e cores
				guide.sections.moves = Os movimentos
				guide.sections.l1 = A primeira camada
				guide.sections.l2 = A segunda camada
				guide.sections.l3 = A terceira camada
				guide.sections.cross = A cruz amarela
				guide.sections.floor = A face amarela
				guide.sections.corners = Colocar os cantos
				guide.sections.edges = Colocar as arestas
				guide.sections.algs = Resumo dos algoritmos
				guide.find = Segurem o cubo com o amarelo em cima e carreguem no desenho parecido com ele. Nas fases da terceira camada o cubo é visto de cima: a face da frente está na parte de baixo do desenho.
				guide.intro.0 = Este guia resolve o cubo por camadas: primeiro a branca, depois a do meio e por fim a amarela. Não é o método mais curto, mas bastam poucas sequências breves.
				guide.intro.1 = Encontrem o caso parecido com o vosso cubo e carreguem em “{apply}”: a sequência é executada no cubo 3D, a partir da forma como o veem nesse momento (U é a face de cima, F a que está à vossa frente).
				guide.intro.2 = “{whiteUp}” e “{yellowUp}” voltam a pôr o cubo na posição dos desenhos. “{undo}” neste painel anula toda a última sequência.
				guide.source = Método por camadas de David Singmaster (“Notes on Rubik's Magic Cube”, 1980), do guia de Gianfranco Bo, BASE Cinque:
				guide.parts.faces = As seis faces têm o nome da sua posição quando olham para o cubo:
				guide.parts.layers = O cubo tem três camadas:
				guide.parts.top = camada de cima
				guide.parts.middle = camada do meio
				guide.parts.bottom = camada de baixo
				guide.parts.pieces = É formado por três tipos de peças:
				guide.parts.centre = Os 6 <b>centros</b> têm uma só cor. Nunca mudam de lugar e indicam a cor de cada face.
				guide.parts.edge = As 12 <b>arestas</b> têm duas cores. Podem mover-se, mas continuam sempre a ser arestas.
				guide.parts.corner = Os 8 <b>cantos</b> têm três cores. Podem mover-se, mas continuam sempre a ser cantos.
				guide.parts.colours = O branco é oposto ao amarelo, o azul ao verde e o vermelho ao laranja.
				guide.moves.0 = Um <b>movimento</b> é a rotação de uma face um quarto de volta (90°) em torno do seu centro.
				guide.moves.1 = Uma letra sozinha, por exemplo <b>R</b>, indica o sentido horário. Uma letra com apóstrofo, por exemplo <b>R'</b>, indica o sentido anti-horário. O sentido é sempre o que se vê olhando para essa face do lado de fora do cubo.
				guide.moves.2 = Carreguem num movimento para o ver no cubo.
				guide.l1.0 = Comecem pela camada branca, que se resolve por intuição. Mantenham o branco em cima.
				guide.l1.1 = Façam primeiro uma cruz com o centro branco e as suas quatro arestas. A outra cor de cada aresta deve coincidir com o centro da face lateral.
				guide.l1.2 = Depois completem a camada colocando os quatro cantos brancos.
				guide.l1.3 = Nos desenhos, os quadrados cinzentos podem ser de qualquer cor.
				guide.l2.0 = Virem o cubo ao contrário: agora o branco está em baixo e o amarelo em cima. Daqui em diante nenhuma sequência pode estragar a primeira camada.
				guide.l2.1 = Rodem a face de cima até estarem num dos dois casos e apliquem o seu algoritmo. Repitam no máximo quatro vezes, rodando todo o cubo, porque há no máximo quatro arestas para colocar.
				guide.l2.2 = Durante um algoritmo rodem apenas as faces. Nunca mudem a posição de todo o cubo, a não ser que a sequência o diga.
				guide.l2.3 = Se uma aresta está na segunda camada, mas no lugar errado
				guide.l2.4 = Coloquem primeiro todas as arestas que estão na camada de cima. Depois usem o algoritmo A ou sim(A) para pôr uma aresta qualquer da camada de cima no lugar da errada: esta passa para a camada de cima, pronta para ser bem colocada.
				guide.l3.0 = A partir de agora só a terceira camada pode mudar. Há quatro fases:
				guide.l3.1 = Cada caso tem dois desenhos: o cubo em perspetiva e a vista de cima, rodeada pela fila superior das quatro faces laterais (a da frente em baixo). Os pontos amarelos indicam os quadrados amarelos que a perspetiva esconde.
				guide.cross = Olhem só para o centro e para as quatro arestas da face de cima: os cantos não contam. Rodem todo o cubo até encontrarem um dos três casos. Se a cruz já estiver feita, passem à fase seguinte.
				guide.floor = Agora os cantos: toda a face de cima deve ficar amarela. Rodem todo o cubo até encontrarem o vosso caso. Os casos 1 e 2 precisam de um só algoritmo; os outros transformam-se num desses dois após o primeiro algoritmo C.
				guide.corners.0 = A face de cima é amarela, mas as suas peças podem estar no lugar errado. Comecem pelos cantos: um canto está no lugar quando as suas cores laterais coincidem com os centros das duas faces laterais em que toca. Rodem todo o cubo até reconhecerem um caso.
				guide.corners.1 = Se, rodando apenas a face U, os quatro cantos ficam no lugar, rodem-na e passem às arestas.
				guide.corners.2 = Se, mesmo rodando todo o cubo e a face U, não reconhecerem nenhum caso, apliquem uma vez o algoritmo D a partir de qualquer posição e rodem U até só um canto estar no lugar: estão no caso 1 ou 2.
				guide.edges = Última fase: faltam só as arestas da camada de cima. Uma aresta está no lugar quando a sua cor lateral coincide com o centro dessa face. Rodem todo o cubo até reconhecerem um caso.
				guide.algs = Todos os algoritmos do guia, com o amarelo em cima. sim(A) é o algoritmo A visto ao espelho, e assim para os outros.
				guide.cases.l2.0 = A aresta a colocar está na camada de cima, por cima da face da frente, e deve ir para entre a face da frente e a da direita.
				guide.cases.l2.1 = É o caso 1 visto ao espelho: a aresta deve ir para entre a face da frente e a da esquerda.
				guide.cases.cross.0 = Só o centro é amarelo. O algoritmo B leva-vos ao caso 2.
				guide.cases.cross.1 = Uma linha amarela vai da esquerda para a direita. O algoritmo B, seguido de uma rotação de 180° de todo o cubo, leva-vos ao caso 3.
				guide.cases.cross.2 = Um “L” amarelo é formado pelo centro e pelas arestas de trás e da esquerda. O algoritmo B completa a cruz.
				guide.cases.floor.0 = Três cantos para virar: só o da frente à esquerda tem o amarelo em cima.
				guide.cases.floor.1 = É o caso 1 visto ao espelho: só o canto da frente à direita tem o amarelo em cima.
				guide.cases.floor.2 = Dois cantos para virar: os dois da frente mostram o amarelo para vocês.
				guide.cases.floor.3 = Dois cantos para virar, ambos à esquerda: um mostra o amarelo para a frente, o outro para trás.
				guide.cases.floor.4 = Dois cantos opostos para virar: só o da frente à direita e o de trás à esquerda têm o amarelo em cima.
				guide.cases.floor.5 = Quatro cantos para virar: os da esquerda mostram o amarelo à esquerda, os da direita à direita.
				guide.cases.floor.6 = Quatro cantos para virar: os de trás mostram o amarelo para trás, o da frente à esquerda para a esquerda, o da frente à direita para a direita.
				guide.cases.corners.0 = O canto da frente à esquerda está no lugar. Vistos de cima, os outros três devem trocar entre si no sentido horário.
				guide.cases.corners.1 = É o caso 1 visto ao espelho: o canto da frente à direita está no lugar e os outros três devem trocar entre si no sentido anti-horário.
				guide.cases.corners.2 = Dois cantos do mesmo lado estão trocados (aqui o lado esquerdo). Façam o movimento U', até três vezes se for preciso, e rodem todo o cubo: encontrarão o caso 1 ou 2.
				guide.cases.corners.3 = Nenhum canto está no lugar: os da frente vão para trás e os de trás para a frente.
				guide.cases.edges.0 = A aresta de trás está no lugar. Vistas de cima, as outras três devem trocar entre si no sentido horário.
				guide.cases.edges.1 = É o caso 1 visto ao espelho: a aresta de trás está no lugar e as outras três devem trocar entre si no sentido anti-horário.
				guide.cases.edges.2 = Nenhuma aresta está no lugar. Apliquem a sequência do caso 1: depois uma aresta ficará no lugar. Rodem todo o cubo até essa aresta estar atrás: estão no caso 1 ou 2.
				"""),
			new Lang("ro", "Română", """
				title = Cubul Rubik 3D
				moves = Mișcări
				time = Timp
				record = Record
				faceMoves = Mișcări fețe
				viewRot = Rotire vedere
				actions = Acțiuni
				left = Stânga
				right = Dreapta
				up = Sus
				down = Jos
				scramble = Amestecare
				reset = Reset
				undo = Anulare
				history = Istoric
				algorithms = Algoritmi
				keyboard = Tastatură
				colors = Culori
				algSexy = Mișcarea sexy
				algSune = Sune
				algAntiSune = Anti-Sune
				algTPerm = Permutarea T
				algCross = Crucea OLL
				algYPerm = Permutarea Y
				algAPerm = Permutarea A
				kbCW = mișcare CW
				kbInv = +tastă inv.
				kbArrows = Săgeți
				kbRotate = rotire vedere
				kbUndo = anulare
				kbScramble = amestecare
				kbReset = reset
				colWhite = Alb
				colYellow = Galben
				colRed = Roșu
				colOrange = Portocaliu
				colBlue = Albastru
				colGreen = Verde
				colWhiteLong = Alb — U (sus)
				colYellowLong = Galben — D (jos)
				colRedLong = Roșu — F (față)
				colOrangeLong = Portocaliu — B (spate)
				colBlueLong = Albastru — R (dreapta)
				colGreenLong = Verde — L (stânga)
				hint = Trageți pentru rotire · Scroll pentru zoom
				solved = Rezolvat!
				newChallenge = Provocare nouă
				movesSuffix = mișcări
				guide.guide = Ghid
				guide.apply = Aplicați pe cub
				guide.choose = Alegeți cazul
				guide.caseN = Cazul {n}
				guide.algo = Algoritmul {x}
				guide.step = Pasul {n} din {t}
				guide.start = Poziția inițială
				guide.goCase = Mergeți la cazul {n}
				guide.result = Rezultat
				guide.whiteUp = Alb sus
				guide.yellowUp = Galben sus
				guide.close = Închideți
				guide.cubeCw = rotiți tot cubul cu 90° în sens orar
				guide.cubeCcw = rotiți tot cubul cu 90° în sens antiorar
				guide.cubeHalf = rotiți tot cubul cu 180°
				guide.cw = sens orar
				guide.ccw = sens antiorar
				guide.faces.U = sus
				guide.faces.D = jos
				guide.faces.L = stânga
				guide.faces.R = dreapta
				guide.faces.F = față
				guide.faces.B = spate
				guide.sections.find = Găsește-ți cazul
				guide.sections.intro = Introducere
				guide.sections.parts = Piese și culori
				guide.sections.moves = Mișcările
				guide.sections.l1 = Primul strat
				guide.sections.l2 = Al doilea strat
				guide.sections.l3 = Al treilea strat
				guide.sections.cross = Crucea galbenă
				guide.sections.floor = Fața galbenă
				guide.sections.corners = Așezarea colțurilor
				guide.sections.edges = Așezarea muchiilor
				guide.sections.algs = Rezumatul algoritmilor
				guide.find = Țineți cubul cu galbenul sus și apăsați desenul care îi seamănă. La fazele stratului al treilea cubul este văzut de sus: fața dinspre voi este în partea de jos a desenului.
				guide.intro.0 = Acest ghid rezolvă cubul strat cu strat: întâi cel alb, apoi cel din mijloc, la sfârșit cel galben. Nu este metoda cea mai scurtă, dar ajung câteva secvențe scurte de mișcări.
				guide.intro.1 = Găsiți cazul care seamănă cu cubul vostru și apăsați „{apply}”: secvența se execută pe cubul 3D, pornind de la felul în care îl vedeți în acel moment (U este fața de sus, F cea din fața voastră).
				guide.intro.2 = „{whiteUp}” și „{yellowUp}” readuc cubul în poziția din desene. „{undo}” din acest panou anulează toată ultima secvență.
				guide.source = Metoda pe straturi a lui David Singmaster („Notes on Rubik's Magic Cube”, 1980), din ghidul lui Gianfranco Bo, BASE Cinque:
				guide.parts.faces = Cele șase fețe se numesc după poziția lor când priviți cubul:
				guide.parts.layers = Cubul are trei straturi:
				guide.parts.top = stratul de sus
				guide.parts.middle = stratul din mijloc
				guide.parts.bottom = stratul de jos
				guide.parts.pieces = Este format din trei feluri de piese:
				guide.parts.centre = Cele 6 <b>centre</b> au o singură culoare. Nu își schimbă niciodată locul și arată culoarea fiecărei fețe.
				guide.parts.edge = Cele 12 <b>muchii</b> au două culori. Se pot deplasa, dar rămân mereu muchii.
				guide.parts.corner = Cele 8 <b>colțuri</b> au trei culori. Se pot deplasa, dar rămân mereu colțuri.
				guide.parts.colours = Albul este opus galbenului, albastrul verdelui, roșul portocaliului.
				guide.moves.0 = O <b>mișcare</b> este rotirea unei fețe cu un sfert de tură (90°) în jurul centrului ei.
				guide.moves.1 = O literă singură, de exemplu <b>R</b>, înseamnă sens orar. O literă cu apostrof, de exemplu <b>R'</b>, înseamnă sens antiorar. Sensul este mereu cel văzut când priviți fața din afara cubului.
				guide.moves.2 = Apăsați o mișcare ca să o vedeți pe cub.
				guide.l1.0 = Începeți cu stratul alb, care se poate rezolva din intuiție. Țineți albul sus.
				guide.l1.1 = Faceți întâi o cruce din centrul alb și cele patru muchii ale lui. Cealaltă culoare a fiecărei muchii trebuie să se potrivească cu centrul feței laterale.
				guide.l1.2 = Apoi completați stratul așezând cele patru colțuri albe.
				guide.l1.3 = În desene, pătratele gri pot avea orice culoare.
				guide.l2.0 = Întoarceți cubul: acum albul este jos și galbenul sus. De aici înainte nicio secvență nu trebuie să strice primul strat.
				guide.l2.1 = Rotiți fața de sus până ajungeți într-unul dintre cele două cazuri, apoi aplicați algoritmul lui. Repetați de cel mult patru ori, rotind tot cubul, fiindcă sunt cel mult patru muchii de așezat.
				guide.l2.2 = În timpul unui algoritm rotiți doar fețele. Nu schimbați niciodată poziția întregului cub, decât dacă o cere secvența.
				guide.l2.3 = Dacă o muchie este în al doilea strat, dar la locul greșit
				guide.l2.4 = Așezați întâi toate muchiile aflate în stratul de sus. Apoi folosiți algoritmul A sau sim(A) ca să puneți o muchie oarecare din stratul de sus în locul celei greșite: aceasta trece în stratul de sus, gata să fie așezată corect.
				guide.l3.0 = De acum înainte se poate schimba doar al treilea strat. Sunt patru faze:
				guide.l3.1 = Fiecare caz are două desene: cubul în perspectivă și vederea de sus, înconjurată de rândul superior al celor patru fețe laterale (cea din față este jos). Punctele galbene arată pătratele galbene ascunse de perspectivă.
				guide.cross = Priviți doar centrul și cele patru muchii ale feței de sus: colțurile nu contează. Rotiți tot cubul până găsiți unul dintre cele trei cazuri. Dacă crucea există deja, treceți la faza următoare.
				guide.floor = Acum colțurile: toată fața de sus trebuie să devină galbenă. Rotiți tot cubul până vă găsiți cazul. Cazurile 1 și 2 cer un singur algoritm; celelalte devin unul dintre acestea două după primul algoritm C.
				guide.corners.0 = Fața de sus este galbenă, dar piesele ei pot fi la locul greșit. Începeți cu colțurile: un colț este la locul lui când culorile sale laterale se potrivesc cu centrele celor două fețe laterale pe care le atinge. Rotiți tot cubul până recunoașteți un caz.
				guide.corners.1 = Dacă rotind numai fața U toate cele patru colțuri ajung la loc, rotiți-o și treceți la muchii.
				guide.corners.2 = Dacă, oricum ați roti tot cubul și fața U, nu recunoașteți niciun caz, aplicați o dată algoritmul D din orice poziție, apoi rotiți U până când un singur colț este la locul lui: sunteți în cazul 1 sau 2.
				guide.edges = Ultima fază: au rămas doar muchiile stratului de sus. O muchie este la locul ei când culoarea sa laterală se potrivește cu centrul acelei fețe. Rotiți tot cubul până recunoașteți un caz.
				guide.algs = Toți algoritmii ghidului, cu galbenul sus. sim(A) este algoritmul A văzut în oglindă, la fel și pentru ceilalți.
				guide.cases.l2.0 = Muchia de așezat este în stratul de sus, deasupra feței din față, și trebuie să ajungă între fața din față și cea din dreapta.
				guide.cases.l2.1 = Este cazul 1 văzut în oglindă: muchia trebuie să ajungă între fața din față și cea din stânga.
				guide.cases.cross.0 = Doar centrul este galben. Algoritmul B vă duce la cazul 2.
				guide.cases.cross.1 = O linie galbenă merge de la stânga la dreapta. Algoritmul B, urmat de o rotire cu 180° a întregului cub, vă duce la cazul 3.
				guide.cases.cross.2 = Un „L” galben este format din centru și din muchiile din spate și din stânga. Algoritmul B completează crucea.
				guide.cases.floor.0 = Trei colțuri de întors: doar cel din față-stânga are galbenul sus.
				guide.cases.floor.1 = Este cazul 1 văzut în oglindă: doar colțul din față-dreapta are galbenul sus.
				guide.cases.floor.2 = Două colțuri de întors: cele două din față au galbenul spre voi.
				guide.cases.floor.3 = Două colțuri de întors, ambele în stânga: unul are galbenul spre față, celălalt spre spate.
				guide.cases.floor.4 = Două colțuri opuse de întors: doar cel din față-dreapta și cel din spate-stânga au galbenul sus.
				guide.cases.floor.5 = Patru colțuri de întors: cele din stânga au galbenul spre stânga, cele din dreapta spre dreapta.
				guide.cases.floor.6 = Patru colțuri de întors: cele din spate au galbenul spre spate, cel din față-stânga spre stânga, cel din față-dreapta spre dreapta.
				guide.cases.corners.0 = Colțul din față-stânga este la locul lui. Văzute de sus, celelalte trei trebuie să se schimbe între ele în sens orar.
				guide.cases.corners.1 = Este cazul 1 văzut în oglindă: colțul din față-dreapta este la locul lui, iar celelalte trei trebuie să se schimbe între ele în sens antiorar.
				guide.cases.corners.2 = Două colțuri de pe aceeași latură sunt inversate între ele (aici latura stângă). Faceți mișcarea U', de până la trei ori dacă este nevoie, și rotiți tot cubul: veți găsi cazul 1 sau 2.
				guide.cases.corners.3 = Niciun colț nu este la locul lui: cele din față merg în spate, iar cele din spate în față.
				guide.cases.edges.0 = Muchia din spate este la locul ei. Văzute de sus, celelalte trei trebuie să se schimbe între ele în sens orar.
				guide.cases.edges.1 = Este cazul 1 văzut în oglindă: muchia din spate este la locul ei, iar celelalte trei trebuie să se schimbe între ele în sens antiorar.
				guide.cases.edges.2 = Nicio muchie nu este la locul ei. Aplicați secvența cazului 1: după aceea o muchie va fi la locul ei. Rotiți tot cubul până când acea muchie este în spate: sunteți în cazul 1 sau 2.
				"""),
			new Lang("uk", "Українська", """
				title = Куб Рубіка 3D
				moves = Ходи
				time = Час
				record = Рекорд
				faceMoves = Ходи граней
				viewRot = Обертання
				actions = Дії
				left = Ліво
				right = Право
				up = Вгору
				down = Вниз
				scramble = Перемішати
				reset = Скинути
				undo = Скасувати
				history = Історія
				algorithms = Алгоритми
				keyboard = Клавіатура
				colors = Кольори
				algSexy = Піф-паф
				algSune = Суне
				algAntiSune = Анти-Суне
				algTPerm = T-перестановка
				algCross = Хрест OLL
				algYPerm = Y-перестановка
				algAPerm = A-перестановка
				kbCW = хід CW
				kbInv = +клав. інв.
				kbArrows = Стрілки
				kbRotate = обертання
				kbUndo = скасувати
				kbScramble = перемішати
				kbReset = скинути
				colWhite = Білий
				colYellow = Жовтий
				colRed = Червоний
				colOrange = Помаранчевий
				colBlue = Синій
				colGreen = Зелений
				colWhiteLong = Білий — U (верх)
				colYellowLong = Жовтий — D (низ)
				colRedLong = Червоний — F (перед)
				colOrangeLong = Помаранчевий — B (зад)
				colBlueLong = Синій — R (право)
				colGreenLong = Зелений — L (ліво)
				hint = Перетягніть для обертання · Прокрутка для зуму
				solved = Вирішено!
				newChallenge = Нове завдання
				movesSuffix = ходів
				guide.guide = Посібник
				guide.apply = Виконати на кубі
				guide.choose = Виберіть випадок
				guide.caseN = Випадок {n}
				guide.algo = Алгоритм {x}
				guide.step = Крок {n} з {t}
				guide.start = Початкове положення
				guide.goCase = До випадку {n}
				guide.result = Результат
				guide.whiteUp = Білий зверху
				guide.yellowUp = Жовтий зверху
				guide.close = Закрити
				guide.cubeCw = поверніть увесь куб на 90° за годинниковою стрілкою
				guide.cubeCcw = поверніть увесь куб на 90° проти годинникової стрілки
				guide.cubeHalf = поверніть увесь куб на 180°
				guide.cw = за годинниковою стрілкою
				guide.ccw = проти годинникової стрілки
				guide.faces.U = верх
				guide.faces.D = низ
				guide.faces.L = ліво
				guide.faces.R = право
				guide.faces.F = перед
				guide.faces.B = зад
				guide.sections.find = Знайдіть свій випадок
				guide.sections.intro = Вступ
				guide.sections.parts = Деталі та кольори
				guide.sections.moves = Ходи
				guide.sections.l1 = Перший шар
				guide.sections.l2 = Другий шар
				guide.sections.l3 = Третій шар
				guide.sections.cross = Жовтий хрест
				guide.sections.floor = Жовта грань
				guide.sections.corners = Розставлення кутів
				guide.sections.edges = Розставлення ребер
				guide.sections.algs = Перелік алгоритмів
				guide.find = Тримайте куб жовтим догори та натисніть на схожий малюнок. Для етапів третього шару куб показано зверху: передня грань — у нижній частині малюнка.
				guide.intro.0 = Цей посібник складає куб шар за шаром: спочатку білий, потім середній і наприкінці жовтий. Це не найкоротший спосіб, але вистачає кількох коротких послідовностей ходів.
				guide.intro.1 = Знайдіть випадок, схожий на ваш куб, і натисніть «{apply}»: послідовність виконається на 3D-кубі відносно того, як ви бачите його в цю мить (U — верхня грань, F — та, що перед вами).
				guide.intro.2 = «{whiteUp}» і «{yellowUp}» повертають куб у положення з малюнків. «{undo}» на цій панелі скасовує всю останню послідовність.
				guide.source = Пошаровий метод Девіда Сінгмастера («Notes on Rubik's Magic Cube», 1980), за посібником Джанфранко Бо, BASE Cinque:
				guide.parts.faces = Шість граней називаються за їхнім положенням, коли ви дивитеся на куб:
				guide.parts.layers = Куб має три шари:
				guide.parts.top = верхній шар
				guide.parts.middle = середній шар
				guide.parts.bottom = нижній шар
				guide.parts.pieces = Він складається з трьох видів деталей:
				guide.parts.centre = 6 <b>центрів</b> мають один колір. Вони ніколи не змінюють місця і показують колір кожної грані.
				guide.parts.edge = 12 <b>ребер</b> мають два кольори. Вони можуть рухатися, але завжди залишаються ребрами.
				guide.parts.corner = 8 <b>кутів</b> мають три кольори. Вони можуть рухатися, але завжди залишаються кутами.
				guide.parts.colours = Білий навпроти жовтого, синій навпроти зеленого, червоний навпроти помаранчевого.
				guide.moves.0 = <b>Хід</b> — це поворот однієї грані на чверть оберту (90°) навколо її центра.
				guide.moves.1 = Літера без апострофа, наприклад <b>R</b>, означає поворот за годинниковою стрілкою. Літера з апострофом, наприклад <b>R'</b>, — проти годинникової стрілки. Напрямок завжди такий, яким його видно, коли дивитися на цю грань ззовні куба.
				guide.moves.2 = Натисніть на хід, щоб побачити його на кубі.
				guide.l1.0 = Почніть із білого шару, який можна скласти інтуїтивно. Тримайте білий зверху.
				guide.l1.1 = Спочатку складіть хрест із білого центра та чотирьох його ребер. Другий колір кожного ребра має збігатися з центром бічної грані.
				guide.l1.2 = Потім поставте на місце чотири білі кути, щоб завершити шар.
				guide.l1.3 = На малюнках сірі квадратики можуть бути будь-якого кольору.
				guide.l2.0 = Переверніть куб: тепер білий знизу, а жовтий зверху. Відтепер жодна послідовність не повинна зіпсувати перший шар.
				guide.l2.1 = Повертайте верхню грань, доки не отримаєте один із двох випадків, і виконайте його алгоритм. Повторіть щонайбільше чотири рази, повертаючи весь куб, бо потрібно поставити не більше чотирьох ребер.
				guide.l2.2 = Під час алгоритму повертайте лише грані. Ніколи не змінюйте положення всього куба, якщо цього не вимагає послідовність.
				guide.l2.3 = Якщо ребро в другому шарі, але не на своєму місці
				guide.l2.4 = Спочатку поставте всі ребра, які є у верхньому шарі. Потім за допомогою алгоритму A або sim(A) поставте будь-яке ребро верхнього шару на місце неправильного: воно перейде у верхній шар, і його можна буде поставити як слід.
				guide.l3.0 = Відтепер може змінюватися лише третій шар. Є чотири етапи:
				guide.l3.1 = Кожен випадок має два малюнки: куб у перспективі та вид зверху, навколо якого показано верхній ряд чотирьох бічних граней (передня — знизу). Жовті крапки позначають жовті квадратики, яких не видно в перспективі.
				guide.cross = Дивіться лише на центр і чотири ребра верхньої грані: кути не мають значення. Повертайте весь куб, доки не знайдете один із трьох випадків. Якщо хрест уже є, переходьте до наступного етапу.
				guide.floor = Тепер кути: уся верхня грань має стати жовтою. Повертайте весь куб, доки не знайдете свій випадок. Для випадків 1 і 2 вистачає одного алгоритму; інші після першого алгоритму C перетворюються на один із цих двох.
				guide.corners.0 = Верхня грань жовта, але її деталі можуть бути не на своїх місцях. Почніть із кутів: кут стоїть на місці, коли його бічні кольори збігаються з центрами двох бічних граней, яких він торкається. Повертайте весь куб, доки не впізнаєте випадок.
				guide.corners.1 = Якщо після повороту лише грані U усі чотири кути стають на місце, поверніть її та переходьте до ребер.
				guide.corners.2 = Якщо, хоч як ви повертаєте весь куб і грань U, жодного випадку не впізнати, один раз виконайте алгоритм D з будь-якого положення, а потім повертайте U, доки на місці не буде лише один кут: це випадок 1 або 2.
				guide.edges = Останній етап: залишилися тільки ребра верхнього шару. Ребро стоїть на місці, коли його бічний колір збігається з центром цієї грані. Повертайте весь куб, доки не впізнаєте випадок.
				guide.algs = Усі алгоритми посібника, жовтий зверху. sim(A) — це дзеркальне відображення A, так само й для інших.
				guide.cases.l2.0 = Потрібне ребро — у верхньому шарі над передньою гранню; його місце між передньою та правою гранями.
				guide.cases.l2.1 = Дзеркальне відображення випадку 1: місце ребра між передньою та лівою гранями.
				guide.cases.cross.0 = Жовтий лише центр. Алгоритм B приводить до випадку 2.
				guide.cases.cross.1 = Жовта лінія йде зліва направо. Алгоритм B, а потім поворот усього куба на 180° приводять до випадку 3.
				guide.cases.cross.2 = Жовту «L» утворюють центр, заднє та ліве ребра. Алгоритм B завершує хрест.
				guide.cases.floor.0 = Треба повернути три кути: жовтий зверху лише в передньому лівому.
				guide.cases.floor.1 = Дзеркальне відображення випадку 1: жовтий зверху лише в передньому правому куті.
				guide.cases.floor.2 = Треба повернути два кути: в обох передніх жовтий дивиться на вас.
				guide.cases.floor.3 = Треба повернути два кути, обидва зліва: в одного жовтий дивиться вперед, в іншого — назад.
				guide.cases.floor.4 = Треба повернути два протилежні кути: жовтий зверху лише в передньому правому та задньому лівому.
				guide.cases.floor.5 = Треба повернути чотири кути: у лівих жовтий дивиться вліво, у правих — управо.
				guide.cases.floor.6 = Треба повернути чотири кути: у задніх жовтий дивиться назад, у передньому лівому — вліво, у передньому правому — управо.
				guide.cases.corners.0 = Передній лівий кут на місці. Якщо дивитися зверху, інші три мають переміститися по колу за годинниковою стрілкою.
				guide.cases.corners.1 = Дзеркальне відображення випадку 1: передній правий кут на місці, а інші три мають переміститися по колу проти годинникової стрілки.
				guide.cases.corners.2 = Два кути з одного боку переставлені між собою (тут — лівий бік). Зробіть хід U', за потреби до трьох разів, і повертайте весь куб: ви знайдете випадок 1 або 2.
				guide.cases.corners.3 = Жоден кут не на місці: передні мають бути ззаду, а задні — спереду.
				guide.cases.edges.0 = Заднє ребро на місці. Якщо дивитися зверху, інші три мають переміститися по колу за годинниковою стрілкою.
				guide.cases.edges.1 = Дзеркальне відображення випадку 1: заднє ребро на місці, а інші три мають переміститися по колу проти годинникової стрілки.
				guide.cases.edges.2 = Жодне ребро не на місці. Виконайте послідовність випадку 1: після неї одне ребро стане на місце. Повертайте весь куб, доки це ребро не буде ззаду: це випадок 1 або 2.
				"""),
			new Lang("el", "Ελληνικά", """
				title = Κύβος Rubik 3D
				moves = Κινήσεις
				time = Χρόνος
				record = Ρεκόρ
				faceMoves = Κινήσεις
				viewRot = Στροφή
				actions = Ενέργειες
				left = Αριστ.
				right = Δεξιά
				up = Ανω
				down = Κάτω
				scramble = Ανακάτευση
				reset = Επαναφ.
				undo = Αναίρεση
				history = Ιστορικό
				algorithms = Αλγόριθμοι
				keyboard = Πληκτρολόγιο
				colors = Χρώματα
				algSexy = Σέξι κίνηση
				algSune = Σούνε
				algAntiSune = Αντι-Σούνε
				algTPerm = Μετάθεση T
				algCross = Σταυρός OLL
				algYPerm = Μετάθεση Y
				algAPerm = Μετάθεση A
				kbCW = κίν. CW
				kbInv = +πλήκτρο αν.
				kbArrows = Βέλη
				kbRotate = στροφή
				kbUndo = αναίρεση
				kbScramble = ανακάτευση
				kbReset = επαναφ.
				colWhite = Λευκό
				colYellow = Κίτρινο
				colRed = Κόκκινο
				colOrange = Πορτοκαλί
				colBlue = Μπλε
				colGreen = Πράσινο
				colWhiteLong = Λευκό — U (άνω)
				colYellowLong = Κίτρινο — D (κάτω)
				colRedLong = Κόκκινο — F (μπροστά)
				colOrangeLong = Πορτοκαλί — B (πίσω)
				colBlueLong = Μπλε — R (δεξιά)
				colGreenLong = Πράσινο — L (αριστερά)
				hint = Σύρε για στροφή · Scroll για ζούμ
				solved = Επιλύθηκε!
				newChallenge = Νέα πρόκληση
				movesSuffix = κινήσεις
				guide.guide = Οδηγός
				guide.apply = Εφαρμογή στον κύβο
				guide.choose = Διαλέξτε την περίπτωση
				guide.caseN = Περίπτωση {n}
				guide.algo = Αλγόριθμος {x}
				guide.step = Βήμα {n} από {t}
				guide.start = Αρχική θέση
				guide.goCase = Στην περίπτωση {n}
				guide.result = Αποτέλεσμα
				guide.whiteUp = Λευκό πάνω
				guide.yellowUp = Κίτρινο πάνω
				guide.close = Κλείσιμο
				guide.cubeCw = στρέψτε όλο τον κύβο κατά 90° δεξιόστροφα
				guide.cubeCcw = στρέψτε όλο τον κύβο κατά 90° αριστερόστροφα
				guide.cubeHalf = στρέψτε όλο τον κύβο κατά 180°
				guide.cw = δεξιόστροφα
				guide.ccw = αριστερόστροφα
				guide.faces.U = πάνω
				guide.faces.D = κάτω
				guide.faces.L = αριστερά
				guide.faces.R = δεξιά
				guide.faces.F = μπροστά
				guide.faces.B = πίσω
				guide.sections.find = Βρείτε την περίπτωσή σας
				guide.sections.intro = Εισαγωγή
				guide.sections.parts = Κομμάτια και χρώματα
				guide.sections.moves = Οι κινήσεις
				guide.sections.l1 = Η πρώτη στρώση
				guide.sections.l2 = Η δεύτερη στρώση
				guide.sections.l3 = Η τρίτη στρώση
				guide.sections.cross = Ο κίτρινος σταυρός
				guide.sections.floor = Η κίτρινη έδρα
				guide.sections.corners = Τοποθέτηση των γωνιών
				guide.sections.edges = Τοποθέτηση των ακμών
				guide.sections.algs = Σύνοψη αλγορίθμων
				guide.find = Κρατήστε τον κύβο με το κίτρινο πάνω και πατήστε το σχέδιο που του μοιάζει. Στις φάσεις της τρίτης στρώσης ο κύβος φαίνεται από πάνω: η μπροστινή έδρα είναι στο κάτω μέρος του σχεδίου.
				guide.intro.0 = Ο οδηγός λύνει τον κύβο στρώση στρώση: πρώτα τη λευκή, μετά τη μεσαία και τέλος την κίτρινη. Δεν είναι η συντομότερη μέθοδος, αλλά αρκούν λίγες σύντομες ακολουθίες κινήσεων.
				guide.intro.1 = Βρείτε την περίπτωση που μοιάζει με τον κύβο σας και πατήστε «{apply}»: η ακολουθία εκτελείται στον τρισδιάστατο κύβο, με βάση το πώς τον βλέπετε εκείνη τη στιγμή (U είναι η πάνω έδρα, F αυτή που έχετε μπροστά σας).
				guide.intro.2 = Τα «{whiteUp}» και «{yellowUp}» επαναφέρουν τον κύβο στη θέση των σχεδίων. Η «{undo}» σε αυτό το πλαίσιο ακυρώνει ολόκληρη την τελευταία ακολουθία.
				guide.source = Μέθοδος κατά στρώσεις του David Singmaster («Notes on Rubik's Magic Cube», 1980), από τον οδηγό του Gianfranco Bo, BASE Cinque:
				guide.parts.faces = Οι έξι έδρες ονομάζονται από τη θέση τους όπως κοιτάτε τον κύβο:
				guide.parts.layers = Ο κύβος έχει τρεις στρώσεις:
				guide.parts.top = πάνω στρώση
				guide.parts.middle = μεσαία στρώση
				guide.parts.bottom = κάτω στρώση
				guide.parts.pieces = Αποτελείται από τρία είδη κομματιών:
				guide.parts.centre = Τα 6 <b>κέντρα</b> έχουν ένα χρώμα. Δεν αλλάζουν ποτέ θέση και δείχνουν το χρώμα κάθε έδρας.
				guide.parts.edge = Οι 12 <b>ακμές</b> έχουν δύο χρώματα. Μετακινούνται, αλλά παραμένουν πάντα ακμές.
				guide.parts.corner = Οι 8 <b>γωνίες</b> έχουν τρία χρώματα. Μετακινούνται, αλλά παραμένουν πάντα γωνίες.
				guide.parts.colours = Το λευκό είναι απέναντι από το κίτρινο, το μπλε από το πράσινο, το κόκκινο από το πορτοκαλί.
				guide.moves.0 = <b>Κίνηση</b> είναι η περιστροφή μιας έδρας κατά ένα τέταρτο του κύκλου (90°) γύρω από το κέντρο της.
				guide.moves.1 = Ένα γράμμα μόνο του, π.χ. <b>R</b>, σημαίνει δεξιόστροφα. Ένα γράμμα με απόστροφο, π.χ. <b>R'</b>, σημαίνει αριστερόστροφα. Η φορά είναι πάντα αυτή που βλέπετε κοιτάζοντας την έδρα από έξω από τον κύβο.
				guide.moves.2 = Πατήστε μια κίνηση για να τη δείτε στον κύβο.
				guide.l1.0 = Ξεκινήστε από τη λευκή στρώση, που λύνεται με τη διαίσθηση. Κρατήστε το λευκό πάνω.
				guide.l1.1 = Φτιάξτε πρώτα έναν σταυρό με το λευκό κέντρο και τις τέσσερις ακμές του. Το άλλο χρώμα κάθε ακμής πρέπει να ταιριάζει με το κέντρο της πλαϊνής έδρας.
				guide.l1.2 = Μετά συμπληρώστε τη στρώση βάζοντας στη θέση τους τις τέσσερις λευκές γωνίες.
				guide.l1.3 = Στα σχέδια τα γκρίζα τετράγωνα μπορεί να έχουν οποιοδήποτε χρώμα.
				guide.l2.0 = Αναποδογυρίστε τον κύβο: τώρα το λευκό είναι κάτω και το κίτρινο πάνω. Από εδώ και πέρα καμία ακολουθία δεν πρέπει να χαλάσει την πρώτη στρώση.
				guide.l2.1 = Στρέψτε την πάνω έδρα μέχρι να βρεθείτε σε μία από τις δύο περιπτώσεις και εφαρμόστε τον αλγόριθμό της. Επαναλάβετε το πολύ τέσσερις φορές, στρέφοντας όλο τον κύβο, γιατί οι ακμές που μένουν είναι το πολύ τέσσερις.
				guide.l2.2 = Κατά τη διάρκεια ενός αλγορίθμου στρέφετε μόνο τις έδρες. Μην αλλάζετε ποτέ τη θέση ολόκληρου του κύβου, εκτός αν το λέει η ακολουθία.
				guide.l2.3 = Αν μια ακμή είναι στη δεύτερη στρώση, αλλά σε λάθος θέση
				guide.l2.4 = Τοποθετήστε πρώτα όλες τις ακμές που βρίσκονται στην πάνω στρώση. Μετά χρησιμοποιήστε τον αλγόριθμο A ή sim(A) για να βάλετε μια οποιαδήποτε ακμή της πάνω στρώσης στη θέση της λανθασμένης: αυτή περνά στην πάνω στρώση, έτοιμη να τοποθετηθεί σωστά.
				guide.l3.0 = Από εδώ και πέρα μπορεί να αλλάζει μόνο η τρίτη στρώση. Οι φάσεις είναι τέσσερις:
				guide.l3.1 = Κάθε περίπτωση έχει δύο σχέδια: τον κύβο σε προοπτική και την όψη από πάνω, με την πάνω σειρά των τεσσάρων πλαϊνών εδρών γύρω της (η μπροστινή είναι κάτω). Οι κίτρινες κουκκίδες δείχνουν κίτρινα τετράγωνα που κρύβει η προοπτική.
				guide.cross = Κοιτάξτε μόνο το κέντρο και τις τέσσερις ακμές της πάνω έδρας: οι γωνίες δεν μετράνε. Στρέψτε όλο τον κύβο μέχρι να βρείτε μία από τις τρεις περιπτώσεις. Αν ο σταυρός υπάρχει ήδη, περάστε στην επόμενη φάση.
				guide.floor = Τώρα οι γωνίες: όλη η πάνω έδρα πρέπει να γίνει κίτρινη. Στρέψτε όλο τον κύβο μέχρι να βρείτε την περίπτωσή σας. Για τις περιπτώσεις 1 και 2 αρκεί ένας αλγόριθμος· οι άλλες γίνονται μία από αυτές τις δύο μετά τον πρώτο αλγόριθμο C.
				guide.corners.0 = Η πάνω έδρα είναι κίτρινη, αλλά τα κομμάτια της μπορεί να είναι σε λάθος θέση. Αρχίστε από τις γωνίες: μια γωνία είναι στη θέση της όταν τα πλαϊνά της χρώματα ταιριάζουν με τα κέντρα των δύο πλαϊνών εδρών που αγγίζει. Στρέψτε όλο τον κύβο μέχρι να αναγνωρίσετε μια περίπτωση.
				guide.corners.1 = Αν στρέφοντας μόνο την έδρα U μπαίνουν στη θέση τους και οι τέσσερις γωνίες, στρέψτε την και περάστε στις ακμές.
				guide.corners.2 = Αν, όπως κι αν στρέψετε όλο τον κύβο και την έδρα U, δεν αναγνωρίζετε καμία περίπτωση, εφαρμόστε μία φορά τον αλγόριθμο D από οποιαδήποτε θέση και μετά στρέψτε την U μέχρι να είναι στη θέση της μόνο μία γωνία: είστε στην περίπτωση 1 ή 2.
				guide.edges = Τελευταία φάση: μένουν μόνο οι ακμές της πάνω στρώσης. Μια ακμή είναι στη θέση της όταν το πλαϊνό της χρώμα ταιριάζει με το κέντρο εκείνης της έδρας. Στρέψτε όλο τον κύβο μέχρι να αναγνωρίσετε μια περίπτωση.
				guide.algs = Όλοι οι αλγόριθμοι του οδηγού, με το κίτρινο πάνω. Ο sim(A) είναι ο A όπως φαίνεται στον καθρέφτη, και το ίδιο ισχύει για τους άλλους.
				guide.cases.l2.0 = Η ακμή που θα τοποθετήσετε είναι στην πάνω στρώση, πάνω από την μπροστινή έδρα, και πρέπει να πάει ανάμεσα στην μπροστινή και τη δεξιά έδρα.
				guide.cases.l2.1 = Είναι η περίπτωση 1 στον καθρέφτη: η ακμή πρέπει να πάει ανάμεσα στην μπροστινή και την αριστερή έδρα.
				guide.cases.cross.0 = Κίτρινο είναι μόνο το κέντρο. Ο αλγόριθμος B σας φέρνει στην περίπτωση 2.
				guide.cases.cross.1 = Μια κίτρινη γραμμή πάει από αριστερά προς τα δεξιά. Ο αλγόριθμος B και μετά μια στροφή όλου του κύβου κατά 180° σας φέρνουν στην περίπτωση 3.
				guide.cases.cross.2 = Ένα κίτρινο «L» σχηματίζεται από το κέντρο, την πίσω και την αριστερή ακμή. Ο αλγόριθμος B συμπληρώνει τον σταυρό.
				guide.cases.floor.0 = Τρεις γωνίες για στρίψιμο: μόνο η μπροστινή αριστερή έχει το κίτρινο πάνω.
				guide.cases.floor.1 = Είναι η περίπτωση 1 στον καθρέφτη: μόνο η μπροστινή δεξιά γωνία έχει το κίτρινο πάνω.
				guide.cases.floor.2 = Δύο γωνίες για στρίψιμο: οι δύο μπροστινές έχουν το κίτρινο προς εσάς.
				guide.cases.floor.3 = Δύο γωνίες για στρίψιμο, και οι δύο αριστερά: η μία έχει το κίτρινο προς τα μπροστά, η άλλη προς τα πίσω.
				guide.cases.floor.4 = Δύο απέναντι γωνίες για στρίψιμο: μόνο η μπροστινή δεξιά και η πίσω αριστερή έχουν το κίτρινο πάνω.
				guide.cases.floor.5 = Τέσσερις γωνίες για στρίψιμο: οι αριστερές έχουν το κίτρινο προς τα αριστερά, οι δεξιές προς τα δεξιά.
				guide.cases.floor.6 = Τέσσερις γωνίες για στρίψιμο: οι πίσω έχουν το κίτρινο προς τα πίσω, η μπροστινή αριστερή προς τα αριστερά, η μπροστινή δεξιά προς τα δεξιά.
				guide.cases.corners.0 = Η μπροστινή αριστερή γωνία είναι στη θέση της. Από πάνω, οι άλλες τρεις πρέπει να αλλάξουν θέσεις κυκλικά δεξιόστροφα.
				guide.cases.corners.1 = Είναι η περίπτωση 1 στον καθρέφτη: η μπροστινή δεξιά γωνία είναι στη θέση της και οι άλλες τρεις πρέπει να αλλάξουν θέσεις κυκλικά αριστερόστροφα.
				guide.cases.corners.2 = Δύο γωνίες της ίδιας πλευράς έχουν αλλάξει θέση μεταξύ τους (εδώ η αριστερή πλευρά). Κάντε την κίνηση U', έως τρεις φορές αν χρειαστεί, και στρέψτε όλο τον κύβο: θα βρείτε την περίπτωση 1 ή 2.
				guide.cases.corners.3 = Καμία γωνία δεν είναι στη θέση της: οι μπροστινές πρέπει να πάνε πίσω και οι πίσω μπροστά.
				guide.cases.edges.0 = Η πίσω ακμή είναι στη θέση της. Από πάνω, οι άλλες τρεις πρέπει να αλλάξουν θέσεις κυκλικά δεξιόστροφα.
				guide.cases.edges.1 = Είναι η περίπτωση 1 στον καθρέφτη: η πίσω ακμή είναι στη θέση της και οι άλλες τρεις πρέπει να αλλάξουν θέσεις κυκλικά αριστερόστροφα.
				guide.cases.edges.2 = Καμία ακμή δεν είναι στη θέση της. Εφαρμόστε την ακολουθία της περίπτωσης 1: μετά μία ακμή θα είναι στη θέση της. Στρέψτε όλο τον κύβο μέχρι αυτή η ακμή να είναι πίσω: είστε στην περίπτωση 1 ή 2.
				"""),
			new Lang("la", "Latina", """
				title = Cubus Rubici 3D
				moves = Motus
				time = Tempus
				record = Recordum
				faceMoves = Motus faciei
				viewRot = Rotatio visus
				actions = Actiones
				left = Sinister
				right = Dexter
				up = Sursum
				down = Deorsum
				scramble = Miscere
				reset = Renovare
				undo = Revocare
				history = Historia
				algorithms = Algorithmi
				keyboard = Claviatura
				colors = Colores
				algSexy = Motus venustus
				algSune = Sune
				algAntiSune = Anti-Sune
				algTPerm = Permutatio T
				algCross = Crux OLL
				algYPerm = Permutatio Y
				algAPerm = Permutatio A
				kbCW = motus CW
				kbInv = +clavis inv.
				kbArrows = Sagittae
				kbRotate = rotare visum
				kbUndo = revocare
				kbScramble = miscere
				kbReset = renovare
				colWhite = Album
				colYellow = Flavum
				colRed = Rubrum
				colOrange = Aurantiacum
				colBlue = Caeruleum
				colGreen = Viride
				colWhiteLong = Album — U (supra)
				colYellowLong = Flavum — D (infra)
				colRedLong = Rubrum — F (ante)
				colOrangeLong = Aurantiacum — B (post)
				colBlueLong = Caeruleum — R (dextra)
				colGreenLong = Viride — L (sinistra)
				hint = Trahe ad rotandum · Volve ad zoomare
				solved = Solutum!
				newChallenge = Novum certamen
				movesSuffix = motus
				guide.guide = Institutio
				guide.apply = Cubo applicare
				guide.choose = Casum eligite
				guide.caseN = Casus {n}
				guide.algo = Algorithmus {x}
				guide.step = Gradus {n} ex {t}
				guide.start = Positio prima
				guide.goCase = Ad casum {n}
				guide.result = Exitus
				guide.whiteUp = Album supra
				guide.yellowUp = Flavum supra
				guide.close = Claudere
				guide.cubeCw = totum cubum dextrorsum vertite per 90°
				guide.cubeCcw = totum cubum sinistrorsum vertite per 90°
				guide.cubeHalf = totum cubum vertite per 180°
				guide.cw = dextrorsum
				guide.ccw = sinistrorsum
				guide.faces.U = supra
				guide.faces.D = infra
				guide.faces.L = sinistra
				guide.faces.R = dextra
				guide.faces.F = ante
				guide.faces.B = post
				guide.sections.find = Casum tuum inveni
				guide.sections.intro = Prooemium
				guide.sections.parts = Partes et colores
				guide.sections.moves = Motus
				guide.sections.l1 = Primum stratum
				guide.sections.l2 = Secundum stratum
				guide.sections.l3 = Tertium stratum
				guide.sections.cross = Crux flava
				guide.sections.floor = Facies flava
				guide.sections.corners = Angulos collocare
				guide.sections.edges = Margines collocare
				guide.sections.algs = Summa algorithmorum
				guide.find = Cubum tenete flavo supra posito et imaginem ei similem premite. In gradibus tertii strati cubus desuper videtur: facies anterior est in ima parte imaginis.
				guide.intro.0 = Haec institutio cubum per strata solvit: primum album, deinde medium, postremo flavum. Non est via brevissima, sed pauci breves ordines motuum sufficiunt.
				guide.intro.1 = Casum cubo vestro similem invenite et “{apply}” premite: ordo motuum in cubo 3D perficitur, prout eum illo tempore videtis (U est facies superior, F ea quae ante vos est).
				guide.intro.2 = “{whiteUp}” et “{yellowUp}” cubum in positionem imaginum reducunt. “{undo}” in hac tabula totum ultimum ordinem motuum revocat.
				guide.source = Methodus per strata Davidis Singmaster (“Notes on Rubik's Magic Cube”, 1980), ex institutione Gianfranci Bo, BASE Cinque:
				guide.parts.faces = Sex facies nomen habent a loco suo, cum cubum aspicitis:
				guide.parts.layers = Cubus tria strata habet:
				guide.parts.top = stratum superius
				guide.parts.middle = stratum medium
				guide.parts.bottom = stratum inferius
				guide.parts.pieces = Ex tribus generibus partium constat:
				guide.parts.centre = Sex <b>centra</b> unum colorem habent. Locum numquam mutant et colorem cuiusque faciei indicant.
				guide.parts.edge = Duodecim <b>margines</b> duos colores habent. Moveri possunt, sed semper margines manent.
				guide.parts.corner = Octo <b>anguli</b> tres colores habent. Moveri possunt, sed semper anguli manent.
				guide.parts.colours = Album flavo oppositum est, caeruleum viridi, rubrum aurantiaco.
				guide.moves.0 = <b>Motus</b> est conversio unius faciei per quartam partem orbis (90°) circa centrum suum.
				guide.moves.1 = Littera sola, velut <b>R</b>, dextrorsum significat, sicut horologii indices moventur. Littera cum apostropho, velut <b>R'</b>, sinistrorsum significat. Conversio semper ea est quam videtis faciem extra cubum aspicientes.
				guide.moves.2 = Motum premite ut eum in cubo videatis.
				guide.l1.0 = Incipite a strato albo, quod sine regulis solvi potest. Album supra tenete.
				guide.l1.1 = Primum crucem facite ex centro albo et quattuor marginibus eius. Alter color cuiusque marginis congruere debet cum centro faciei lateralis.
				guide.l1.2 = Deinde quattuor angulos albos collocate, ut stratum perficiatis.
				guide.l1.3 = In imaginibus quadrata cana cuiuslibet coloris esse possunt.
				guide.l2.0 = Cubum invertite: nunc album infra est, flavum supra. Abhinc nullus ordo motuum primum stratum turbare debet.
				guide.l2.1 = Faciem superiorem vertite donec in uno ex duobus casibus sitis, deinde algorithmum eius applicate. Hoc iterate ad summum quater, totum cubum vertentes, quia ad summum quattuor margines collocandi sunt.
				guide.l2.2 = Dum algorithmum perficitis, facies tantum vertite. Positionem totius cubi numquam mutate, nisi ordo motuum id iubet.
				guide.l2.3 = Si margo in secundo strato est, sed loco falso
				guide.l2.4 = Primum omnes margines qui in strato superiore sunt collocate. Deinde algorithmo A vel sim(A) quemlibet marginem strati superioris in locum falsi ponite: falsus in stratum superius transit, ut recte collocari possit.
				guide.l3.0 = Abhinc solum tertium stratum mutari potest. Quattuor sunt gradus:
				guide.l3.1 = Quisque casus duas imagines habet: cubum oblique visum et prospectum desuper, circa quem est ordo superior quattuor facierum lateralium (anterior infra). Puncta flava quadrata flava indicant quae in priore imagine latent.
				guide.cross = Centrum tantum et quattuor margines faciei superioris aspicite: anguli nihil valent. Totum cubum vertite donec unum ex tribus casibus inveniatis. Si crux iam adest, ad gradum proximum transite.
				guide.floor = Nunc anguli: tota facies superior flava fieri debet. Totum cubum vertite donec casum vestrum inveniatis. Casibus 1 et 2 unus algorithmus sufficit; ceteri post primum algorithmum C in unum ex his duobus mutantur.
				guide.corners.0 = Facies superior flava est, sed partes eius loco falso esse possunt. Incipite ab angulis: angulus suo loco est cum colores eius laterales congruunt cum centris duarum facierum lateralium quas tangit. Totum cubum vertite donec casum agnoscatis.
				guide.corners.1 = Si sola facie U versa omnes quattuor anguli suo loco sunt, eam vertite et ad margines transite.
				guide.corners.2 = Si, quomodocumque totum cubum et faciem U vertitis, nullum casum agnoscitis, algorithmum D semel applicate ex qualibet positione, deinde U vertite donec unus tantum angulus suo loco sit: in casu 1 vel 2 estis.
				guide.edges = Ultimus gradus: soli margines strati superioris restant. Margo suo loco est cum color eius lateralis congruit cum centro illius faciei. Totum cubum vertite donec casum agnoscatis.
				guide.algs = Omnes algorithmi institutionis, flavo supra posito. sim(A) est algorithmus A in speculo visus, et sic de ceteris.
				guide.cases.l2.0 = Margo collocandus in strato superiore est, super faciem anteriorem, et inter faciem anteriorem et dextram ire debet.
				guide.cases.l2.1 = Est casus 1 in speculo visus: margo inter faciem anteriorem et sinistram ire debet.
				guide.cases.cross.0 = Solum centrum flavum est. Algorithmus B ad casum 2 ducit.
				guide.cases.cross.1 = Linea flava a sinistra ad dextram currit. Algorithmus B, deinde conversio totius cubi per 180°, ad casum 3 ducunt.
				guide.cases.cross.2 = Littera “L” flava ex centro et marginibus posteriore et sinistro fit. Algorithmus B crucem perficit.
				guide.cases.floor.0 = Tres anguli vertendi: solus anterior sinister flavum supra habet.
				guide.cases.floor.1 = Est casus 1 in speculo visus: solus angulus anterior dexter flavum supra habet.
				guide.cases.floor.2 = Duo anguli vertendi: duo anteriores flavum ad vos ostendunt.
				guide.cases.floor.3 = Duo anguli vertendi, ambo a sinistra: alter flavum ante ostendit, alter post.
				guide.cases.floor.4 = Duo anguli oppositi vertendi: soli anterior dexter et posterior sinister flavum supra habent.
				guide.cases.floor.5 = Quattuor anguli vertendi: sinistri flavum ad sinistram ostendunt, dextri ad dextram.
				guide.cases.floor.6 = Quattuor anguli vertendi: posteriores flavum post ostendunt, anterior sinister ad sinistram, anterior dexter ad dextram.
				guide.cases.corners.0 = Angulus anterior sinister suo loco est. Desuper visi, ceteri tres dextrorsum loca mutare debent.
				guide.cases.corners.1 = Est casus 1 in speculo visus: angulus anterior dexter suo loco est, ceteri tres sinistrorsum loca mutare debent.
				guide.cases.corners.2 = Duo anguli eiusdem lateris inter se permutati sunt (hic latus sinistrum). Motum U' facite, si opus est usque ad ter, et totum cubum vertite: casum 1 vel 2 invenietis.
				guide.cases.corners.3 = Nullus angulus suo loco est: anteriores post ire debent, posteriores ante.
				guide.cases.edges.0 = Margo posterior suo loco est. Desuper visi, ceteri tres dextrorsum loca mutare debent.
				guide.cases.edges.1 = Est casus 1 in speculo visus: margo posterior suo loco est, ceteri tres sinistrorsum loca mutare debent.
				guide.cases.edges.2 = Nullus margo suo loco est. Ordinem motuum casus 1 applicate: postea unus margo suo loco erit. Totum cubum vertite donec ille margo post sit: in casu 1 vel 2 estis.
				"""),
			new Lang("zh", "中文", """
				title = 魔方魔3D
				moves = 步数
				time = 时间
				record = 记录
				faceMoves = 面操作
				viewRot = 调整视角
				actions = 操作
				left = 左
				right = 右
				up = 上
				down = 下
				scramble = 打乱
				reset = 重置
				undo = 撤销
				history = 历史
				algorithms = 公式
				keyboard = 键盘
				colors = 颜色
				algSexy = 上左下右
				algSune = 小鱼公式
				algAntiSune = 反小鱼公式
				algTPerm = T 置换
				algCross = OLL 十字
				algYPerm = Y 置换
				algAPerm = A 置换
				kbCW = CW转动
				kbInv = +逆转
				kbArrows = 方向键
				kbRotate = 旋转视角
				kbUndo = 撤销
				kbScramble = 打乱
				kbReset = 重置
				colWhite = 白
				colYellow = 黄
				colRed = 红
				colOrange = 橙
				colBlue = 蓝
				colGreen = 绿
				colWhiteLong = 白 — U (上)
				colYellowLong = 黄 — D (下)
				colRedLong = 红 — F (前)
				colOrangeLong = 橙 — B (后)
				colBlueLong = 蓝 — R (右)
				colGreenLong = 绿 — L (左)
				hint = 拖动旋转 · 滚轮缩放
				solved = 完成！
				newChallenge = 新挑战
				movesSuffix = 步
				guide.guide = 教程
				guide.apply = 应用到魔方
				guide.choose = 选择情况
				guide.caseN = 情况{n}
				guide.algo = 公式{x}
				guide.step = 第{n}步，共{t}步
				guide.start = 初始状态
				guide.goCase = 前往情况{n}
				guide.result = 结果
				guide.whiteUp = 白色朝上
				guide.yellowUp = 黄色朝上
				guide.close = 关闭
				guide.cubeCw = 整个魔方顺时针转90°
				guide.cubeCcw = 整个魔方逆时针转90°
				guide.cubeHalf = 整个魔方转180°
				guide.cw = 顺时针
				guide.ccw = 逆时针
				guide.faces.U = 上
				guide.faces.D = 下
				guide.faces.L = 左
				guide.faces.R = 右
				guide.faces.F = 前
				guide.faces.B = 后
				guide.sections.find = 查找您的情况
				guide.sections.intro = 简介
				guide.sections.parts = 块与颜色
				guide.sections.moves = 转动
				guide.sections.l1 = 第一层
				guide.sections.l2 = 第二层
				guide.sections.l3 = 第三层
				guide.sections.cross = 黄色十字
				guide.sections.floor = 黄色面
				guide.sections.corners = 角块归位
				guide.sections.edges = 棱块归位
				guide.sections.algs = 公式汇总
				guide.find = 让黄色朝上拿着魔方，按下与它相似的图。第三层各阶段的图是从上往下看的：前面位于图的下方。
				guide.intro.0 = 本教程用层先法还原魔方：先白色层，再中间层，最后黄色层。这不是步数最少的方法，但只需几组简短的公式。
				guide.intro.1 = 找到与您的魔方相似的情况，按“{apply}”：公式会按您当时看到的方向在3D魔方上执行（U是上面，F是正对您的面）。
				guide.intro.2 = “{whiteUp}”和“{yellowUp}”可让魔方回到图中的位置。本面板中的“{undo}”会撤销整组上一个公式。
				guide.source = David Singmaster 的层先法（《Notes on Rubik's Magic Cube》，1980年），取自 Gianfranco Bo 的教程，BASE Cinque：
				guide.parts.faces = 六个面按您看魔方时的位置命名：
				guide.parts.layers = 魔方有三层：
				guide.parts.top = 上层
				guide.parts.middle = 中层
				guide.parts.bottom = 下层
				guide.parts.pieces = 它由三种块组成：
				guide.parts.centre = 6个<b>中心块</b>只有一种颜色。它们的位置永远不变，决定了每个面的颜色。
				guide.parts.edge = 12个<b>棱块</b>有两种颜色。它们可以移动，但永远是棱块。
				guide.parts.corner = 8个<b>角块</b>有三种颜色。它们可以移动，但永远是角块。
				guide.parts.colours = 白色对黄色，蓝色对绿色，红色对橙色。
				guide.moves.0 = 一次<b>转动</b>是指一个面绕其中心转四分之一圈（90°）。
				guide.moves.1 = 单独的字母（如<b>R</b>）表示顺时针。带撇号的字母（如<b>R'</b>）表示逆时针。方向总是以从魔方外面正对该面时看到的为准。
				guide.moves.2 = 按下一个转动，即可在魔方上看到效果。
				guide.l1.0 = 从白色层开始，这一层凭直觉就能完成。保持白色朝上。
				guide.l1.1 = 先用白色中心块和它的四个棱块拼出十字。每个棱块的另一种颜色必须与侧面的中心块一致。
				guide.l1.2 = 然后把四个白色角块放到位，完成这一层。
				guide.l1.3 = 图中的灰色方格可以是任何颜色。
				guide.l2.0 = 把魔方翻过来：现在白色在下，黄色在上。从这里开始，任何公式都不能破坏第一层。
				guide.l2.1 = 转动上面，直到出现两种情况之一，然后应用对应的公式。转动整个魔方重复操作，最多四次，因为最多有四个棱块要归位。
				guide.l2.2 = 执行公式时只转动各个面。除非公式中有说明，否则绝不要改变整个魔方的方向。
				guide.l2.3 = 如果某个棱块在第二层，但位置不对
				guide.l2.4 = 先把上层中的所有棱块归位。然后用公式A或sim(A)，把上层的任意一个棱块放到错误棱块的位置：错误的棱块会移到上层，之后就能正确归位。
				guide.l3.0 = 从现在起只有第三层可以改变。共有四个阶段：
				guide.l3.1 = 每种情况有两张图：魔方的立体图，以及俯视图，俯视图四周是四个侧面的最上一行（前面在下方）。黄色圆点表示立体图中看不到的黄色方格。
				guide.cross = 只看上面的中心块和四个棱块，角块不用管。转动整个魔方，直到找到三种情况之一。如果十字已经完成，请进入下一阶段。
				guide.floor = 现在处理角块：整个上面都要变成黄色。转动整个魔方，直到找到您的情况。情况1和2只需一个公式；其他情况在第一次公式C之后会变成这两种之一。
				guide.corners.0 = 上面已是黄色，但各块的位置可能不对。先处理角块：当角块的侧面颜色与它所接触的两个侧面的中心块一致时，它就已归位。转动整个魔方，直到认出一种情况。
				guide.corners.1 = 如果只转动U面就能让四个角块全部归位，就转动它，然后处理棱块。
				guide.corners.2 = 如果无论怎样转动整个魔方和U面都认不出任何情况，请从任意方向应用一次公式D，然后转动U，直到只有一个角块归位：这就是情况1或2。
				guide.edges = 最后阶段：只剩上层的棱块。当棱块的侧面颜色与该面的中心块一致时，它就已归位。转动整个魔方，直到认出一种情况。
				guide.algs = 本教程的全部公式，黄色朝上。sim(A)是A的镜像，其他公式同理。
				guide.cases.l2.0 = 要归位的棱块在上层、前面的上方，应放到前面和右面之间。
				guide.cases.l2.1 = 情况1的镜像：棱块应放到前面和左面之间。
				guide.cases.cross.0 = 只有中心块是黄色。公式B会带您到情况2。
				guide.cases.cross.1 = 一条黄线从左到右。先做公式B，再把整个魔方转180°，就到情况3。
				guide.cases.cross.2 = 中心块与后、左两个棱块组成黄色的“L”。公式B即可完成十字。
				guide.cases.floor.0 = 三个角块需要翻转：只有左前角块的黄色朝上。
				guide.cases.floor.1 = 情况1的镜像：只有右前角块的黄色朝上。
				guide.cases.floor.2 = 两个角块需要翻转：前面两个角块的黄色朝向您。
				guide.cases.floor.3 = 两个角块需要翻转，都在左侧：一个黄色朝前，另一个朝后。
				guide.cases.floor.4 = 两个对角的角块需要翻转：只有右前和左后角块的黄色朝上。
				guide.cases.floor.5 = 四个角块需要翻转：左侧的黄色朝左，右侧的黄色朝右。
				guide.cases.floor.6 = 四个角块需要翻转：后面两个的黄色朝后，左前的朝左，右前的朝右。
				guide.cases.corners.0 = 左前角块已归位。从上往下看，其余三个要按顺时针轮换。
				guide.cases.corners.1 = 情况1的镜像：右前角块已归位，其余三个要按逆时针轮换。
				guide.cases.corners.2 = 同一侧的两个角块互换了位置（图中为左侧）。转动U'，必要时最多三次，并转动整个魔方：您会找到情况1或2。
				guide.cases.corners.3 = 没有角块归位：前面的应到后面，后面的应到前面。
				guide.cases.edges.0 = 后面的棱块已归位。从上往下看，其余三个要按顺时针轮换。
				guide.cases.edges.1 = 情况1的镜像：后面的棱块已归位，其余三个要按逆时针轮换。
				guide.cases.edges.2 = 没有棱块归位。应用情况1的公式，之后会有一个棱块归位。转动整个魔方，让这个棱块位于后面：这就是情况1或2。
				"""),
			new Lang("ja", "日本語", """
				title = ルービックキューブ 3D
				moves = 手数
				time = 時間
				record = 記録
				faceMoves = 面の展開
				viewRot = 視点回転
				actions = 操作
				left = 左
				right = 右
				up = 上
				down = 下
				scramble = シャッフル
				reset = リセット
				undo = 戻す
				history = 履歴
				algorithms = アルゴリズム
				keyboard = キーボード
				colors = 色
				algSexy = セクシームーブ
				algSune = スーン
				algAntiSune = アンチスーン
				algTPerm = Tパーム
				algCross = OLLクロス
				algYPerm = Yパーム
				algAPerm = Aパーム
				kbCW = CW回転
				kbInv = +逆回転
				kbArrows = 矢印キー
				kbRotate = 視点回転
				kbUndo = 戻す
				kbScramble = シャッフル
				kbReset = リセット
				colWhite = 白
				colYellow = 黄
				colRed = 赤
				colOrange = 橙
				colBlue = 青
				colGreen = 緑
				colWhiteLong = 白 — U (上)
				colYellowLong = 黄 — D (下)
				colRedLong = 赤 — F (前)
				colOrangeLong = 橙 — B (後)
				colBlueLong = 青 — R (右)
				colGreenLong = 緑 — L (左)
				hint = ドラッグで回転 · スクロールでズーム
				solved = 完成！
				newChallenge = 新しい挑戦
				movesSuffix = 手
				guide.guide = ガイド
				guide.apply = キューブに適用
				guide.choose = ケースを選ぶ
				guide.caseN = ケース{n}
				guide.algo = アルゴリズム{x}
				guide.step = ステップ {n}/{t}
				guide.start = 最初の状態
				guide.goCase = ケース{n}へ
				guide.result = 結果
				guide.whiteUp = 白を上に
				guide.yellowUp = 黄を上に
				guide.close = 閉じる
				guide.cubeCw = キューブ全体を時計回りに90°回す
				guide.cubeCcw = キューブ全体を反時計回りに90°回す
				guide.cubeHalf = キューブ全体を180°回す
				guide.cw = 時計回り
				guide.ccw = 反時計回り
				guide.faces.U = 上
				guide.faces.D = 下
				guide.faces.L = 左
				guide.faces.R = 右
				guide.faces.F = 前
				guide.faces.B = 後ろ
				guide.sections.find = ケースを探す
				guide.sections.intro = はじめに
				guide.sections.parts = パーツと色
				guide.sections.moves = 回し方
				guide.sections.l1 = 1段目
				guide.sections.l2 = 2段目
				guide.sections.l3 = 3段目
				guide.sections.cross = 黄色の十字
				guide.sections.floor = 黄色の面
				guide.sections.corners = コーナーをそろえる
				guide.sections.edges = エッジをそろえる
				guide.sections.algs = アルゴリズム一覧
				guide.find = 黄を上にしてキューブを持ち、似ている図を押してください。3段目の図は真上から見たもので、前の面は図の下側です。
				guide.intro.0 = このガイドはキューブを1段ずつそろえます。最初に白の段、次に真ん中の段、最後に黄の段です。最短の方法ではありませんが、短い手順をいくつか使うだけで解けます。
				guide.intro.1 = 自分のキューブに似たケースを見つけて「{apply}」を押すと、そのとき見えている向きを基準に、3Dキューブで手順が実行されます（Uは上の面、Fは手前の面）。
				guide.intro.2 = 「{whiteUp}」と「{yellowUp}」で、キューブを図と同じ向きに戻せます。このパネルの「{undo}」は、直前の手順全体を取り消します。
				guide.source = David Singmaster の層ごとの解法（『Notes on Rubik's Magic Cube』1980年）。Gianfranco Bo のガイド（BASE Cinque）より：
				guide.parts.faces = 6つの面は、キューブを見たときの位置で呼びます。
				guide.parts.layers = キューブには3つの段があります。
				guide.parts.top = 上の段
				guide.parts.middle = 真ん中の段
				guide.parts.bottom = 下の段
				guide.parts.pieces = パーツは3種類です。
				guide.parts.centre = 6個の<b>センター</b>は1色です。位置は決して変わらず、各面の色を示します。
				guide.parts.edge = 12個の<b>エッジ</b>は2色です。移動しますが、いつまでもエッジのままです。
				guide.parts.corner = 8個の<b>コーナー</b>は3色です。移動しますが、いつまでもコーナーのままです。
				guide.parts.colours = 白の反対は黄、青の反対は緑、赤の反対は橙です。
				guide.moves.0 = <b>1手</b>とは、1つの面をその中心のまわりに4分の1回転（90°）させることです。
				guide.moves.1 = <b>R</b>のように文字だけなら時計回り、<b>R'</b>のようにアポストロフィが付けば反時計回りです。向きは、いつもその面をキューブの外側から見たときのものです。
				guide.moves.2 = 手を押すと、キューブで動きを見られます。
				guide.l1.0 = まず白の段から始めます。ここは直感でそろえられます。白を上にしておきます。
				guide.l1.1 = 最初に、白のセンターと4つのエッジで十字を作ります。エッジのもう一方の色は、側面のセンターと同じでなければなりません。
				guide.l1.2 = 次に4つの白いコーナーを入れて、段を完成させます。
				guide.l1.3 = 図の灰色のマスは、どの色でもかまいません。
				guide.l2.0 = キューブをひっくり返します。白が下、黄が上になります。ここからは、どの手順でも1段目を崩してはいけません。
				guide.l2.1 = 2つのケースのどちらかになるまで上の面を回し、そのアルゴリズムを使います。入れるエッジは最大4つなので、キューブ全体の向きを変えながら、最大4回繰り返します。
				guide.l2.2 = アルゴリズムの途中では面だけを回します。手順に書かれていない限り、キューブ全体の向きを変えてはいけません。
				guide.l2.3 = エッジが2段目にあるのに、場所が違うとき
				guide.l2.4 = まず上の段にあるエッジをすべて入れます。次にアルゴリズムAかsim(A)で、上の段のどれかのエッジを、間違ったエッジの場所に入れます。間違ったエッジは上の段に移り、正しく入れられるようになります。
				guide.l3.0 = ここからは、3段目だけを変えます。段階は4つです。
				guide.l3.1 = 各ケースには図が2つあります。立体図と、真上から見た図です。真上の図のまわりには、4つの側面のいちばん上の列を示しています（前の面が下側）。黄色い点は、立体図では見えない黄色のマスを示します。
				guide.cross = 上の面のセンターと4つのエッジだけを見ます。コーナーは関係ありません。3つのケースのどれかになるまで、キューブ全体の向きを変えます。すでに十字ができていれば、次の段階へ進みます。
				guide.floor = 次はコーナーです。上の面全体を黄色にします。自分のケースが見つかるまで、キューブ全体の向きを変えます。ケース1と2はアルゴリズム1回で終わります。ほかのケースは、最初のアルゴリズムCのあと、この2つのどちらかになります。
				guide.corners.0 = 上の面は黄色ですが、パーツの場所が違うことがあります。まずコーナーです。コーナーの側面の色が、接している2つの側面のセンターと同じなら、正しい場所にあります。ケースが分かるまで、キューブ全体の向きを変えます。
				guide.corners.1 = Uの面を回すだけで4つのコーナーがすべて正しい場所に来るなら、そう回してエッジに進みます。
				guide.corners.2 = キューブ全体やUの面をどう回しても、どのケースにも当てはまらなければ、どの向きからでもアルゴリズムDを1回使い、正しい場所のコーナーが1つだけになるまでUを回します。これでケース1か2です。
				guide.edges = 最後の段階です。残りは上の段のエッジだけです。エッジの側面の色がその面のセンターと同じなら、正しい場所にあります。ケースが分かるまで、キューブ全体の向きを変えます。
				guide.algs = ガイドのすべてのアルゴリズムです（黄が上）。sim(A)はAを鏡に映したもので、ほかも同じです。
				guide.cases.l2.0 = 入れるエッジは上の段の、前の面の上にあります。前の面と右の面の間に入れます。
				guide.cases.l2.1 = ケース1を鏡に映したものです。エッジを前の面と左の面の間に入れます。
				guide.cases.cross.0 = 黄色はセンターだけです。アルゴリズムBでケース2になります。
				guide.cases.cross.1 = 黄色の線が左から右に通っています。アルゴリズムBのあと、キューブ全体を180°回すとケース3になります。
				guide.cases.cross.2 = センターと、後ろと左のエッジが黄色の「L」を作っています。アルゴリズムBで十字が完成します。
				guide.cases.floor.0 = 向きを直すコーナーは3つです。左前だけ黄色が上です。
				guide.cases.floor.1 = ケース1を鏡に映したものです。右前のコーナーだけ黄色が上です。
				guide.cases.floor.2 = 向きを直すコーナーは2つです。前の2つの黄色が手前を向いています。
				guide.cases.floor.3 = 向きを直すコーナーは2つで、どちらも左側です。黄色は一方が前、もう一方が後ろを向いています。
				guide.cases.floor.4 = 対角の2つのコーナーの向きを直します。右前と左後ろだけ黄色が上です。
				guide.cases.floor.5 = 向きを直すコーナーは4つです。左側の黄色は左、右側の黄色は右を向いています。
				guide.cases.floor.6 = 向きを直すコーナーは4つです。後ろの2つの黄色は後ろ、左前は左、右前は右を向いています。
				guide.cases.corners.0 = 左前のコーナーは正しい場所にあります。上から見て、残り3つを時計回りに入れ替えます。
				guide.cases.corners.1 = ケース1を鏡に映したものです。右前のコーナーは正しい場所にあり、残り3つを反時計回りに入れ替えます。
				guide.cases.corners.2 = 同じ側の2つのコーナーが入れ替わっています（図では左側）。U'を必要なら3回まで回し、キューブ全体の向きを変えると、ケース1か2になります。
				guide.cases.corners.3 = 正しい場所のコーナーはありません。前の2つは後ろへ、後ろの2つは前へ行きます。
				guide.cases.edges.0 = 後ろのエッジは正しい場所にあります。上から見て、残り3つを時計回りに入れ替えます。
				guide.cases.edges.1 = ケース1を鏡に映したものです。後ろのエッジは正しい場所にあり、残り3つを反時計回りに入れ替えます。
				guide.cases.edges.2 = 正しい場所のエッジはありません。ケース1の手順を使うと、エッジが1つ正しい場所に来ます。そのエッジが後ろに来るまでキューブ全体の向きを変えます。これでケース1か2です。
				""")
		};
	}

	/**
	 * I due caratteri della pagina, ridotti alle sole lettere che servono.
	 * Syne: Copyright 2019 The Syne Project Authors (https://gitlab.com/bonjour-monde/fonderie/syne-typeface)
	 * DM Mono: Copyright 2020 The DM Mono Project Authors (https://www.github.com/googlefonts/dm-mono)
	 * SIL Open Font License 1.1: https://openfontlicense.org
	 */
	static final class FontData {
		static final String SYNE = """
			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
			AMUAAAABAAUAAAORAeoABwAAJScTIQEjASEB/nL8AQn+o+L+swEIWgIBjv4WAeoAAAEABQAABbEB6gAPAAAlJxMhASMDFwEjASETIxMhBDdo2QEJ/svi/Xb++eL+2wEIzGfiAQlcAgGM/hYBfAH+hQHq/nQBjAAB
			ADwAAANEAeoACwAAAQUnIRUhNSUXITUhAz794wkCLPz4AhkJ/d4DAgFU6SuWlukrlgD//wAj/1UD/AH+AgYARQAAAAEAI/9VA/wB/gA0AAAlJzIeAhUUBgYjIiYmNTMeAjMyNjU0JiMjNTMyNjY1NCYjIgYHIzQ+
			AjMyFhYVFA4CAkYCYKF2QXngmpzZcfsCP2pAd3OMh5WVY3IvZ29qgQT5TIexZJjTbz5wmasFCBw8NUJYLDluURYZCxMnJhJGCxsWIBkjIUNiPx4nTjwxPiMOAAIARgAAAUQCsgADAAcAABMzESMXFSM1SPr6/P4C
			sv4aNZeXAAIARv+rAUQCXQADAAcAABcRMxETIzUzSPoC/v5VAeb+GgIblwAAAQBaAHEBhAGbAAMAABMhESFaASr+1gGb/tYAAAEAGQG0ARMClAAFAAATIyc1MxXSeEH6AbR1a2sAAAIAJQJaAlMC8QADAAcAAAEV
			IzUhFSM1ASP+Ai7+AvGXl5eXAAEAZAJaAm4C8AADAAATNyEFZMoBQP7nAlqWlgAAAAAACQByAAMAAQQJAAAAwgAAAAMAAQQJAAEAHADCAAMAAQQJAAIADgDeAAMAAQQJAAMAMgDsAAMAAQQJAAQAHADCAAMAAQQJ
			AAYAHAEeAAMAAQQJAA4ANgE6AAMAAQQJAQUADAFwAAMAAQQJAQoAEgF8AEMAbwBwAHkAcgBpAGcAaAB0ACAAMgAwADEAOQAgAFQAaABlACAAUwB5AG4AZQAgAFAAcgBvAGoAZQBjAHQAIABBAHUAdABoAG8AcgBz
			ACAAKABoAHQAdABwAHMAOgAvAC8AZwBpAHQAbABhAGIALgBjAG8AbQAvAGIAbwBuAGoAbwB1AHIALQBtAG8AbgBkAGUALwBmAG8AbgBkAGUAcgBpAGUALwBzAHkAbgBlAC0AdAB5AHAAZQBmAGEAYwBlACkAUwB5
			AG4AZQAgAEUAeAB0AHIAYQBCAG8AbABkAFIAZQBnAHUAbABhAHIAMgAuADIAMAAwADsATgBPAE4ARQA7AFMAeQBuAGUALQBFAHgAdAByAGEAQgBvAGwAZABTAHkAbgBlAC0ARQB4AHQAcgBhAEIAbwBsAGQAaAB0
			AHQAcABzADoALwAvAHMAYwByAGkAcAB0AHMALgBzAGkAbAAuAG8AcgBnAC8ATwBGAEwAVwBlAGkAZwBoAHQARQB4AHQAcgBhAEIAbwBsAGQAAwAAAAAAAP9qAEsAAAAAAAAAAAAAAAAAAAAAAAAAAAABAAH//wAP
			""", MONO = """
			AAEAAAALAIAAAwAwT1MvMhimducAAAE4AAAAYGNtYXAi5z5TAAAD/AAAAY5nYXNwAAAAEAAAKxgAAAAIZ2x5ZmS0mnYAAAbIAAAigmhlYWQ4LpYxAAAAvAAAADZoaGVhBjr/4gAAAPQAAAAkaG10eEoWL/sAAAGY
			AAACZGxvY2GLJoKpAAAFjAAAATptYXhwAKgAgwAAARgAAAAgbmFtZSLeO6EAAClMAAABrHBvc3T/nwAzAAAq+AAAACAAAQAAAAEAAJAZ0G9fDzz1CA8D6AAAAADnWalbAAAAAOdZqVsAAP7rAlgDrQAAAAYAAgAA
			AAAAAAABAAAD4P7KAAACWAAA/ikCWAABAAAAAAAAAAAAAAAAAAAAlgABAAAAnABCAAUAPgAEAAEAAAAAAAAAAAAAAAAAAgACAAQCWAH0AAUAAAKKAlgAAABLAooCWAAAAV4AMgEqAAACCwYJBAIBBAEDAAAABwAA
			AAAAAAAAAAAAAENGAAAAQAAgIBQD4P7KAAAD4AE2AAAAAQAAAAAB8AK8AAAAIAADAlgAWAJYABwCWAAcAlgAHAJYADoCWAA6AlgAOwJYADsCWABMAlgATAJYAFICWABSAlgARgJYAEYCWAAAAAAAvwAAAJgAAAC1
			AlgAvwJYAJgCWABYAlgAHAJYABwCWAAcAlgAHAJYABwCWAAcAlgAOAJYABoCWAAaAlgAOQJYAFACWABQAlgAUAJYAFQCWAAdAlgAKQJYAF8CWABVAlgATAJYAFECWAArAlgAMwJYABkCWAAZAlgAGQJYABkCWABH
			AlgAGQJYAEsCWAA6AlgAOwJYADQCWAA0AlgAFQJYAAECWAAdAlgAEAJYAD4CWABMAlgATAJYAEwCWABMAlgATAJYAEcCWABDAlgAQwJYADgCWAA+AlgAPgJYAD4CWABFAlgANwJYAEkCWABbAlgAOAJYAGICWABE
			AlgAGQJYAE4CWAA1AlgANQJYADUCWAA1AlgARQJYAEACWABNAlgAUgJYADUCWABGAlgASQJYAEkCWAAVAlgACAJYADYCWAAnAlgAXgJYACACWABCAlgARgJYADcCWAAtAlgANAJYAC4CWAA7AlgAOQJYADcCWADT
			AlgAkAJYANMCWACQAlgA1AJYANMCWABCAlgA0wJYAD0CWAAMAlgASQJYAEkCWACQAlgAnQJYAGsCWABpAlgAogJYAKYCWACAAlgAAAJYAEQCWAB/AlgA8QJYAAACWAAnAlgARAJYAEQCWABiAlgAXgJYAEACWAAn
			AlgAEAJYACYCWAAaAlgA9wAAAI8AAAC/AAAAvwAAAJ8AAACYAAAAhgAAAOICWAC/AJgA4gCfAI8AvwCGAAAAAQADAAEAAAAMAAQBggAAADAAIAAEABAALwA5AEUATwBlAG8AfgChALcAxADJANMA1gDcAN8A5ADp
			APMA9gD8AQMCGyAU//8AAAAgADAAOgBGAFAAZgBwAKEAtwDBAMcA0wDVANwA3wDhAOcA8wD1APwBAgIYIBT//wAAADEAAP/cAAD/4QAA/8//uwAAAAD/WQAA/1n/eQAAAAD/XgAA/18AAAAA4GoAAQAwAAAATAAA
			AGAAAACIAAAAAACgAKYAAACoAAAAAACmAKwAAACuAAAArgCwAAAAAAAOAG8AgAB0AIMAigCMAIEAdwB4AHMAhABsAH0AawB1AG0AbgCHAIUAhgBxAIsAAQAbABwAHgAfAC8AMAAxADIAMwA0ADYANwA4ADkAOgB7
			AHYAfACJAH8AmgA7AEAAQQBDAEQAVABVAFYAVwBZAFoAXABdAF4AXwBgAHkAjQB6AIgAAgAYABoAGQAdACEAIAAuAC0APAA9AD8APgBCAEYARQBTAFIAAwAJAAUACwAHAA0AAAAAABQALgA6AEYAhQCQAKEArADj
			AO4BKQE0AVQBXwFfAWcBbwF8AYkBpAG4AdIB3gHqAfYCAgIOAkACawJ2ApMCqQK1AsEC1QMJAyADNQNRA2sDegOTA6kD1QPhA+0D+QQcBE0EdASzBMQE5QTxBQMFHwU4BU0FYwWaBaUFsAW7BcYF9wYlBjAGYQaW
			BqEGrAbTBzAHUAd5B6YHvQfVCAoIKwhbCGYIcQh8CK0I3wkDCT4JiAmoCcoJ1QnnCgMKGgowCkYKgAqUCrwK/QsYC00LjQufC+0MLQxDDFEMXQxpDIcMpgzcDOUNBw02DUUNVA11DZYN2Q4cDjgOVA5hDm0OeQ6E
			DpEOkQ7kDvgPCw8gDzUPWw9uD7wQCBBMEFkQYRBpEHEQeRCBEIkQkRCeELkQ1xDoEQ4RHBFBAAAAAgBYAAACAAK8AAMABwAAMxEhESUhESFYAaj+ngEc/uQCvP1EQAI8AAIAHAAAAjwCvAAHAAsAADMTMxMjJyMH
			EwMzAxzRftFzL9wvmlOsUwK8/USoqAIm/tcBKf//ABwAAAI8A60CJgABAAAABwAPADIAzP//ABwAAAI8A4wCJgABAAAABwAQAAAAzAABADr/9AIeAsgAKgAABSImJiczFhYzMjY1NCYmJyYmNTQ2MzIWFyM0JiYj
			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
			EzU7FhYYEzQ9AAAAAAAABwBaAAMAAQQJAAAArgAAAAMAAQQJAAEAHACuAAMAAQQJAAIADgDKAAMAAQQJAAMALADYAAMAAQQJAAQAHACuAAMAAQQJAAYAGgEEAAMAAQQJAA4ANAEeAEMAbwBwAHkAcgBpAGcAaAB0
			ACAAMgAwADIAMAAgAFQAaABlACAARABNACAATQBvAG4AbwAgAFAAcgBvAGoAZQBjAHQAIABBAHUAdABoAG8AcgBzACAAKABoAHQAdABwAHMAOgAvAC8AdwB3AHcALgBnAGkAdABoAHUAYgAuAGMAbwBtAC8AZwBv
			AG8AZwBsAGUAZgBvAG4AdABzAC8AZABtAC0AbQBvAG4AbwApAEQATQAgAE0AbwBuAG8AIABNAGUAZABpAHUAbQBSAGUAZwB1AGwAYQByADEALgAwADAAMAA7AEMARgA7AEQATQBNAG8AbgBvAC0ATQBlAGQAaQB1
			AG0ARABNAE0AbwBuAG8ALQBNAGUAZABpAHUAbQBoAHQAdABwADoALwAvAHMAYwByAGkAcAB0AHMALgBzAGkAbAAuAG8AcgBnAC8ATwBGAEwAAwAAAAAAAP+cADIAAAABAAAAAAAAAAAAAAAAAAAAAAABAAH//wAP
			""";
	}
}