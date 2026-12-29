package ak.dev.nibras.app.create.probe;

/**
 * Reads an image's size and EXIF rotation straight from the first bytes of the file — no decoder, no allocation of pixels, so
 * a 2 MiB prefix is enough and a hostile file cannot make the server decode a bomb. Pure and null-safe: anything it cannot
 * read comes back as {@code null}, never as an exception.
 *
 * <p>Handles JPEG (SOFn + the EXIF orientation tag), PNG (IHDR, APNG), GIF, WebP (VP8, VP8L, VP8X, animation flag) and BMP.</p>
 */
public final class ImageHeader {

    private ImageHeader() { }

    /** @param orientation EXIF orientation 1..8 (1 when absent); {@code width}/{@code height} are as STORED, before rotation */
    public record Info(String format, int width, int height, int orientation, boolean animated) {
        public boolean swapsAxes() { return orientation >= 5 && orientation <= 8; }
        public int orientedWidth() { return swapsAxes() ? height : width; }
        public int orientedHeight() { return swapsAxes() ? width : height; }
    }

    public static Info read(byte[] b) {
        if (b == null || b.length < 12) return null;
        try {
            if (u(b, 0) == 0xFF && u(b, 1) == 0xD8) return jpeg(b);
            if (u(b, 0) == 0x89 && b[1] == 'P' && b[2] == 'N' && b[3] == 'G') return png(b);
            if (b[0] == 'G' && b[1] == 'I' && b[2] == 'F') return gif(b);
            if (b[0] == 'R' && b[1] == 'I' && b[2] == 'F' && b[3] == 'F' && b[8] == 'W' && b[9] == 'E' && b[10] == 'B' && b[11] == 'P') return webp(b);
            if (b[0] == 'B' && b[1] == 'M') return bmp(b);
        } catch (RuntimeException e) {
            return null;
        }
        return null;
    }

    // ── JPEG ──────────────────────────────────────────────────────────────────

    private static Info jpeg(byte[] b) {
        int orientation = 1;
        int i = 2;
        while (i + 4 <= b.length) {
            if (u(b, i) != 0xFF) { i++; continue; }
            int marker = u(b, i + 1);
            if (marker == 0xFF) { i++; continue; }                       // fill byte
            if (marker == 0xD8 || (marker >= 0xD0 && marker <= 0xD7) || marker == 0x01) { i += 2; continue; }
            if (marker == 0xD9 || marker == 0xDA) break;                 // end of image / start of scan: no SOF found
            int len = (u(b, i + 2) << 8) | u(b, i + 3);
            if (len < 2) return null;
            if (marker == 0xE1 && i + 10 <= b.length && b[i + 4] == 'E' && b[i + 5] == 'x' && b[i + 6] == 'i' && b[i + 7] == 'f') {
                orientation = exifOrientation(b, i + 10, Math.min(b.length, i + 2 + len));
            }
            boolean sof = (marker >= 0xC0 && marker <= 0xCF) && marker != 0xC4 && marker != 0xC8 && marker != 0xCC;
            if (sof) {
                if (i + 9 > b.length) return null;
                int h = (u(b, i + 5) << 8) | u(b, i + 6);
                int w = (u(b, i + 7) << 8) | u(b, i + 8);
                return w > 0 && h > 0 ? new Info("jpeg", w, h, orientation, false) : null;
            }
            i += 2 + len;
        }
        return null;
    }

    /** TIFF block starting at {@code start}: byte order, IFD0, tag 0x0112. 1 when absent or unreadable. */
    private static int exifOrientation(byte[] b, int start, int end) {
        if (start + 8 > end) return 1;
        boolean le = b[start] == 'I' && b[start + 1] == 'I';
        if (!le && !(b[start] == 'M' && b[start + 1] == 'M')) return 1;
        long ifd = u32(b, start + 4, le);
        int p = (int) (start + ifd);
        if (ifd < 8 || p + 2 > end) return 1;
        int n = u16(b, p, le);
        for (int k = 0; k < n && p + 2 + (k + 1) * 12 <= end; k++) {
            int e = p + 2 + k * 12;
            if (u16(b, e, le) == 0x0112) {
                int v = u16(b, e + 8, le);
                return v >= 1 && v <= 8 ? v : 1;
            }
        }
        return 1;
    }

    // ── PNG ───────────────────────────────────────────────────────────────────

    private static Info png(byte[] b) {
        if (b.length < 24) return null;
        int w = (int) u32(b, 16, false), h = (int) u32(b, 20, false);
        boolean apng = false;
        for (int i = 24; i + 8 < b.length; i++) {
            if (b[i] == 'a' && b[i + 1] == 'c' && b[i + 2] == 'T' && b[i + 3] == 'L') { apng = true; break; }
            if (b[i] == 'I' && b[i + 1] == 'D' && b[i + 2] == 'A' && b[i + 3] == 'T') break;
        }
        return w > 0 && h > 0 ? new Info("png", w, h, 1, apng) : null;
    }

    // ── GIF ───────────────────────────────────────────────────────────────────

    private static Info gif(byte[] b) {
        int w = u16(b, 6, true), h = u16(b, 8, true);
        boolean animated = false;
        for (int i = 10; i + 11 < b.length; i++) {
            if (b[i] == 'N' && b[i + 1] == 'E' && b[i + 2] == 'T' && b[i + 3] == 'S' && b[i + 4] == 'C' && b[i + 5] == 'A') { animated = true; break; }
        }
        return w > 0 && h > 0 ? new Info("gif", w, h, 1, animated) : null;
    }

    // ── WebP ──────────────────────────────────────────────────────────────────

    private static Info webp(byte[] b) {
        if (b.length < 30) return null;
        String chunk = new String(b, 12, 4, java.nio.charset.StandardCharsets.US_ASCII);
        switch (chunk) {
            case "VP8 " -> {
                if (u(b, 23) != 0x9D || u(b, 24) != 0x01 || u(b, 25) != 0x2A) return null;
                int w = u16(b, 26, true) & 0x3FFF, h = u16(b, 28, true) & 0x3FFF;
                return w > 0 && h > 0 ? new Info("webp", w, h, 1, false) : null;
            }
            case "VP8L" -> {
                if (u(b, 20) != 0x2F) return null;
                long bits = u32(b, 21, true);
                int w = (int) (bits & 0x3FFF) + 1, h = (int) ((bits >> 14) & 0x3FFF) + 1;
                return new Info("webp", w, h, 1, false);
            }
            case "VP8X" -> {
                int flags = u(b, 20);
                int w = 1 + (u(b, 24) | (u(b, 25) << 8) | (u(b, 26) << 16));
                int h = 1 + (u(b, 27) | (u(b, 28) << 8) | (u(b, 29) << 16));
                return new Info("webp", w, h, 1, (flags & 0x02) != 0);
            }
            default -> { return null; }
        }
    }

    // ── BMP ───────────────────────────────────────────────────────────────────

    private static Info bmp(byte[] b) {
        if (b.length < 26) return null;
        int w = (int) u32(b, 18, true), h = Math.abs((int) u32(b, 22, true));
        return w > 0 && h > 0 ? new Info("bmp", w, h, 1, false) : null;
    }

    // ── bytes ─────────────────────────────────────────────────────────────────

    private static int u(byte[] b, int i) { return b[i] & 0xFF; }
    private static int u16(byte[] b, int i, boolean le) { return le ? u(b, i) | (u(b, i + 1) << 8) : (u(b, i) << 8) | u(b, i + 1); }
    private static long u32(byte[] b, int i, boolean le) {
        return le ? ((long) u(b, i)) | ((long) u(b, i + 1) << 8) | ((long) u(b, i + 2) << 16) | ((long) u(b, i + 3) << 24)
                  : ((long) u(b, i) << 24) | ((long) u(b, i + 1) << 16) | ((long) u(b, i + 2) << 8) | (long) u(b, i + 3);
    }
}
