package ak.dev.nibras.app.sharing;

import javax.imageio.ImageIO;
import java.awt.*;
import java.awt.geom.Ellipse2D;
import java.awt.geom.Path2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;

/**
 * The 1200×630 link-preview image (brief §12.4), drawn with java.awt only. The media is shown WHOLE (Fit) over a blurred,
 * darkened copy of itself — never cropped to the card. When there is no approved media (private, pending, flagged, or
 * simply none) it draws the brand card, which carries no user text at all.
 */
public final class SharePreviewImage {

    private SharePreviewImage() {}

    public static final int W = 1200, H = 630;
    private static final Color OXFORD = new Color(0x00, 0x21, 0x47);
    private static final Color DEEP = new Color(0x0A, 0x12, 0x1C);

    /** @param media the approved derivative, or null for the brand card; @param playMark true for reels */
    public static byte[] render(BufferedImage media, boolean playMark) {
        BufferedImage out = new BufferedImage(W, H, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = out.createGraphics();
        try {
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
            g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
            if (media == null || media.getWidth() < 2 || media.getHeight() < 2) {
                brand(g);
            } else {
                backdrop(g, media);
                fit(g, media);
                if (playMark) playMark(g);
            }
        } finally {
            g.dispose();
        }
        return png(out);
    }

    /** Brand card — the only thing ever drawn for non-public or flagged content. */
    public static byte[] brandCard() { return render(null, false); }

    private static void brand(Graphics2D g) {
        g.setPaint(new GradientPaint(0, 0, OXFORD, W, H, DEEP));
        g.fillRect(0, 0, W, H);
        g.setColor(new Color(255, 255, 255, 18));
        g.fill(new Ellipse2D.Double(W - 420, -160, 640, 640));
        g.setColor(Color.WHITE);
        g.setFont(new Font(Font.SERIF, Font.BOLD, 120));
        FontMetrics fm = g.getFontMetrics();
        String word = "Nibras";
        g.drawString(word, (W - fm.stringWidth(word)) / 2, H / 2 + fm.getAscent() / 3);
        g.setColor(new Color(255, 255, 255, 110));
        g.fillRoundRect(W / 2 - 40, H / 2 + 62, 80, 4, 4, 4);
    }

    private static void backdrop(Graphics2D g, BufferedImage media) {
        // cover-scale into a tiny canvas and scale it back up: a cheap, dependency-free blur
        BufferedImage tiny = new BufferedImage(48, 25, BufferedImage.TYPE_INT_RGB);
        Graphics2D t = tiny.createGraphics();
        t.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
        double s = Math.max(48.0 / media.getWidth(), 25.0 / media.getHeight());
        int w = (int) Math.ceil(media.getWidth() * s), h = (int) Math.ceil(media.getHeight() * s);
        t.drawImage(media, (48 - w) / 2, (25 - h) / 2, w, h, null);
        t.dispose();
        g.drawImage(tiny, 0, 0, W, H, null);
        g.setColor(new Color(DEEP.getRed(), DEEP.getGreen(), DEEP.getBlue(), 150));
        g.fillRect(0, 0, W, H);
    }

    private static void fit(Graphics2D g, BufferedImage media) {
        int pad = 24;
        double s = Math.min((W - 2.0 * pad) / media.getWidth(), (H - 2.0 * pad) / media.getHeight());
        int w = Math.max(1, (int) Math.round(media.getWidth() * s)), h = Math.max(1, (int) Math.round(media.getHeight() * s));
        int x = (W - w) / 2, y = (H - h) / 2;
        g.drawImage(media, x, y, w, h, null);
    }

    private static void playMark(Graphics2D g) {
        int r = 56, cx = W / 2, cy = H / 2;
        g.setColor(new Color(0, 0, 0, 120));
        g.fill(new Ellipse2D.Double(cx - r, cy - r, 2.0 * r, 2.0 * r));
        g.setColor(Color.WHITE);
        Path2D tri = new Path2D.Double();
        tri.moveTo(cx - 14, cy - 24);
        tri.lineTo(cx - 14, cy + 24);
        tri.lineTo(cx + 26, cy);
        tri.closePath();
        g.fill(tri);
    }

    private static byte[] png(BufferedImage img) {
        try (ByteArrayOutputStream bos = new ByteArrayOutputStream(64 * 1024)) {
            ImageIO.write(img, "png", bos);
            return bos.toByteArray();
        } catch (java.io.IOException e) {
            throw new IllegalStateException(e);
        }
    }
}
