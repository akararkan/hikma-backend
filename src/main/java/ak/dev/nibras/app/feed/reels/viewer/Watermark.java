package ak.dev.nibras.app.feed.reels.viewer;

import javax.imageio.ImageIO;
import java.awt.*;
import java.awt.geom.RoundRectangle2D;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.file.Path;

/**
 * Renders the download watermark ("@handle · Nibras") as a transparent PNG with Java2D. The installed ffmpeg has no
 * {@code drawtext} (no freetype), so the text is drawn here and composited with ffmpeg's {@code overlay}.
 *
 * <p>White text on a subtle dark rounded plate (Oxford night at 55 %), readable on any video; no yellow.</p>
 */
public final class Watermark {

    private Watermark() { }

    /** The visible text; the handle is the stable account name (Latin by the handle rule), never a display name. */
    public static String text(String handle) {
        String h = handle == null ? "" : handle.replaceAll("[^A-Za-z0-9._-]", "");
        return h.isEmpty() ? "Nibras" : "@" + h + " · Nibras";
    }

    /** Writes the PNG sized for a video {@code videoWidth} pixels wide; returns its file. */
    public static Path render(String handle, int videoWidth, Path out) throws IOException {
        System.setProperty("java.awt.headless", "true");
        String text = text(handle);
        int fontPx = Math.max(14, Math.min(48, Math.round(Math.max(240, videoWidth) / 28f)));
        Font font = new Font(Font.SANS_SERIF, Font.BOLD, fontPx);
        BufferedImage probe = new BufferedImage(1, 1, BufferedImage.TYPE_INT_ARGB);
        Graphics2D pg = probe.createGraphics();
        pg.setFont(font);
        FontMetrics fm = pg.getFontMetrics();
        int padX = Math.round(fontPx * 0.6f), padY = Math.round(fontPx * 0.35f);
        int w = fm.stringWidth(text) + padX * 2;
        int h = fm.getAscent() + fm.getDescent() + padY * 2;
        pg.dispose();
        w += w % 2; h += h % 2;                                       // even sizes keep yuv420p happy downstream
        BufferedImage img = new BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB);
        Graphics2D g = img.createGraphics();
        try {
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
            g.setColor(new Color(10, 18, 28, 140));                    // #0A121C @ 55 %
            g.fill(new RoundRectangle2D.Float(0, 0, w, h, h, h));
            g.setFont(font);
            g.setColor(new Color(255, 255, 255, 235));
            g.drawString(text, padX, padY + fm.getAscent());
        } finally {
            g.dispose();
        }
        ImageIO.write(img, "png", out.toFile());
        return out;
    }
}
