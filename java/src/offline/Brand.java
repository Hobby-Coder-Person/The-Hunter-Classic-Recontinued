package offline;

import java.awt.BasicStroke;
import java.awt.Color;
import java.awt.Font;
import java.awt.Graphics2D;
import java.awt.Image;
import java.awt.RenderingHints;
import java.awt.geom.Ellipse2D;
import java.awt.geom.RoundRectangle2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;

/**
 * Name, version, colours and the icon - drawn in code so the toolkit carries
 * no image files, and no game artwork.
 *
 * {@code offline.Brand --write-ico file.ico} writes the icon the packaged
 * .exe uses.
 */
final class Brand {

    static final String NAME = "theHunter Offline";
    static final String VERSION = "2026.12.17";
    /** The official shutdown, from the publisher's announcement. */
    static final java.time.LocalDate SHUTDOWN = java.time.LocalDate.of(2026, 11, 11);

    static final Color FOREST = new Color(0x2E, 0x4D, 0x2F);
    static final Color GREEN = new Color(0x2E, 0x7D, 0x32);
    static final Color GREEN_DARK = new Color(0x1B, 0x5E, 0x20);
    static final Color AMBER = new Color(0xB2, 0x6A, 0x00);
    static final Color RED = new Color(0xB0, 0x00, 0x20);
    static final Color BLUE = new Color(0x1E, 0x5A, 0x8C);
    static final Color MUTED = new Color(0x5F, 0x63, 0x68);
    static final Color BLAZE = new Color(0xF2, 0x6B, 0x1D);
    static final Color CREAM = new Color(0xF3, 0xEE, 0xE0);

    private Brand() { }

    public static void main(String[] args) throws IOException {
        if (args.length == 2 && args[0].equals("--write-ico")) {
            Files.write(new File(args[1]).toPath(), ico(new int[] { 16, 24, 32, 48, 64, 128, 256 }));
            System.out.println("wrote " + args[1]);
            return;
        }
        System.err.println("usage: offline.Brand --write-ico file.ico");
        System.exit(2);
    }

    /** Window icons at the sizes Windows asks for. */
    static List<Image> windowIcons() {
        List<Image> out = new ArrayList<Image>();
        for (int s : new int[] { 16, 20, 24, 32, 40, 48, 64, 128, 256 }) out.add(icon(s));
        return out;
    }

    /** A rifle-scope reticle on a forest-green tile, with a blaze-orange centre. */
    static BufferedImage icon(int size) {
        BufferedImage img = new BufferedImage(size, size, BufferedImage.TYPE_INT_ARGB);
        Graphics2D g = img.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g.setRenderingHint(RenderingHints.KEY_STROKE_CONTROL, RenderingHints.VALUE_STROKE_PURE);
        double s = size;
        double pad = s * 0.04;
        g.setColor(FOREST);
        g.fill(new RoundRectangle2D.Double(pad, pad, s - 2 * pad, s - 2 * pad, s * 0.28, s * 0.28));

        double c = s / 2;
        double r = s * 0.31;
        float w = (float) Math.max(1.2, s * 0.06);
        g.setColor(CREAM);
        g.setStroke(new BasicStroke(w, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
        g.draw(new Ellipse2D.Double(c - r, c - r, 2 * r, 2 * r));
        double gap = s * 0.09;
        double reach = s * 0.40;
        g.draw(new java.awt.geom.Line2D.Double(c, c - reach, c, c - gap));
        g.draw(new java.awt.geom.Line2D.Double(c, c + gap, c, c + reach));
        g.draw(new java.awt.geom.Line2D.Double(c - reach, c, c - gap, c));
        g.draw(new java.awt.geom.Line2D.Double(c + gap, c, c + reach, c));
        double dot = Math.max(2.5, s * 0.075);
        g.setColor(BLAZE);
        g.fill(new Ellipse2D.Double(c - dot, c - dot, 2 * dot, 2 * dot));
        g.dispose();
        return img;
    }

    /** A Windows .ico holding one PNG per size (supported since Vista). */
    static byte[] ico(int[] sizes) throws IOException {
        List<byte[]> pngs = new ArrayList<byte[]>();
        for (int s : sizes) {
            ByteArrayOutputStream png = new ByteArrayOutputStream();
            javax.imageio.ImageIO.write(icon(s), "png", png);
            pngs.add(png.toByteArray());
        }
        int header = 6 + 16 * sizes.length;
        int total = header;
        for (byte[] p : pngs) total += p.length;
        ByteBuffer b = ByteBuffer.allocate(total).order(ByteOrder.LITTLE_ENDIAN);
        b.putShort((short) 0).putShort((short) 1).putShort((short) sizes.length);
        int offset = header;
        for (int i = 0; i < sizes.length; i++) {
            int s = sizes[i];
            b.put((byte) (s >= 256 ? 0 : s)).put((byte) (s >= 256 ? 0 : s));
            b.put((byte) 0).put((byte) 0);
            b.putShort((short) 1).putShort((short) 32);
            b.putInt(pngs.get(i).length).putInt(offset);
            offset += pngs.get(i).length;
        }
        for (byte[] p : pngs) b.put(p);
        return b.array();
    }

    /**
     * A drawn tick (done) or hollow circle (not yet). Drawn rather than typed:
     * Segoe UI has no check-mark glyph and Swing does not fall back to a font
     * that does, so a character shows up as an empty box.
     */
    static javax.swing.Icon mark(final boolean done, final int size) {
        return new javax.swing.Icon() {
            @Override public int getIconWidth() { return size + 4; }
            @Override public int getIconHeight() { return size; }
            @Override public void paintIcon(java.awt.Component c, java.awt.Graphics g0, int x, int y) {
                Graphics2D g = (Graphics2D) g0.create();
                g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
                g.translate(x, y);
                if (done) {
                    g.setColor(GREEN);
                    g.fill(new Ellipse2D.Double(0, 0, size, size));
                    g.setColor(Color.WHITE);
                    g.setStroke(new BasicStroke(Math.max(1.6f, size / 8f), BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
                    java.awt.geom.Path2D.Double tick = new java.awt.geom.Path2D.Double();
                    tick.moveTo(size * 0.27, size * 0.52);
                    tick.lineTo(size * 0.44, size * 0.69);
                    tick.lineTo(size * 0.74, size * 0.34);
                    g.draw(tick);
                } else {
                    g.setColor(MUTED);
                    g.setStroke(new BasicStroke(Math.max(1.2f, size / 12f)));
                    g.draw(new Ellipse2D.Double(1, 1, size - 2, size - 2));
                }
                g.dispose();
            }
        };
    }

    /** Base UI font: Segoe UI where it exists, the look-and-feel's otherwise. */
    static Font font(float size, int style) {
        Font f = new Font("Segoe UI", style, Math.round(size));
        if (!"Segoe UI".equals(f.getFamily())) f = javax.swing.UIManager.getFont("Label.font");
        if (f == null) f = new Font(Font.SANS_SERIF, style, Math.round(size));
        return f.deriveFont(style, size);
    }

    static long daysUntilShutdown() {
        return java.time.temporal.ChronoUnit.DAYS.between(java.time.LocalDate.now(), SHUTDOWN);
    }
}
