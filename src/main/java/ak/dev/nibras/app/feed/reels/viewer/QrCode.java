package ak.dev.nibras.app.feed.reels.viewer;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * A compact QR Code encoder (ISO/IEC 18004) for share links: byte mode, error-correction level M, versions 1–10
 * (up to 213 bytes — far more than a {@code /reels/{uuid}} link), automatic mask selection by the standard penalty
 * rules. No dependency; verified module-for-module against an independent encoder (see {@code QrCodeTest}).
 */
public final class QrCode {

    private static final int MAX_VERSION = 10;
    /** Level M, versions 1–10: total codewords, EC codewords per block, blocks in group 1, data codewords per group-1 block, blocks in group 2. */
    private static final int[] TOTAL = {0, 26, 44, 70, 100, 134, 172, 196, 242, 292, 346};
    private static final int[] EC_PER_BLOCK = {0, 10, 16, 26, 18, 24, 16, 18, 22, 22, 26};
    private static final int[] G1_BLOCKS = {0, 1, 1, 1, 2, 2, 4, 4, 2, 3, 4};
    private static final int[] G1_DATA = {0, 16, 28, 44, 32, 43, 27, 31, 38, 36, 43};
    private static final int[] G2_BLOCKS = {0, 0, 0, 0, 0, 0, 0, 0, 2, 2, 1};
    private static final int[][] ALIGN = {{}, {}, {6, 18}, {6, 22}, {6, 26}, {6, 30}, {6, 34}, {6, 22, 38}, {6, 24, 42}, {6, 26, 46}, {6, 28, 50}};

    private final int version;
    private final int size;
    private final boolean[][] modules;
    private final int mask;

    private QrCode(int version, boolean[][] modules, int mask) {
        this.version = version; this.size = modules.length; this.modules = modules; this.mask = mask;
    }

    public int version() { return version; }
    public int size() { return size; }
    public int mask() { return mask; }
    public boolean module(int x, int y) { return modules[y][x]; }

    // ── encode ────────────────────────────────────────────────────────────

    public static QrCode encode(String text) { return encode(text, -1); }

    /** @param forcedMask 0–7 to force a mask (tests), or -1 for the lowest-penalty one */
    public static QrCode encode(String text, int forcedMask) {
        byte[] data = text.getBytes(StandardCharsets.UTF_8);
        int version = 1;
        while (version <= MAX_VERSION && capacityBits(version) < 4 + countBits(version) + data.length * 8) version++;
        if (version > MAX_VERSION) throw new IllegalArgumentException("text too long for a version-10 QR code");
        int dataCodewords = dataCodewords(version);

        BitBuffer bb = new BitBuffer();
        bb.append(0b0100, 4);                                     // byte mode
        bb.append(data.length, countBits(version));
        for (byte b : data) bb.append(b & 0xff, 8);
        int capacity = dataCodewords * 8;
        bb.append(0, Math.min(4, capacity - bb.length()));         // terminator
        bb.append(0, (8 - bb.length() % 8) % 8);
        for (int pad = 0xEC; bb.length() < capacity; pad ^= 0xEC ^ 0x11) bb.append(pad, 8);
        byte[] codewords = interleave(version, bb.toBytes());

        boolean[][] best = null;
        int bestMask = 0;
        long bestPenalty = Long.MAX_VALUE;
        for (int m = 0; m < 8; m++) {
            if (forcedMask >= 0 && m != forcedMask) continue;
            boolean[][] grid = new boolean[4 * version + 17][4 * version + 17];
            boolean[][] fn = new boolean[grid.length][grid.length];
            drawFunctionPatterns(version, grid, fn);
            drawCodewords(codewords, grid, fn);
            applyMask(m, grid, fn);
            drawFormat(m, grid, fn);
            long p = forcedMask >= 0 ? 0 : penalty(grid);
            if (p < bestPenalty) { bestPenalty = p; best = grid; bestMask = m; }
        }
        return new QrCode(version, best, bestMask);
    }

    static int countBits(int version) { return version <= 9 ? 8 : 16; }

    static int dataCodewords(int v) { return G1_BLOCKS[v] * G1_DATA[v] + G2_BLOCKS[v] * (G1_DATA[v] + 1); }

    private static int capacityBits(int v) { return dataCodewords(v) * 8; }

    /** Splits into blocks, adds Reed–Solomon EC per block, interleaves data then EC codewords. */
    static byte[] interleave(int v, byte[] data) {
        int ecLen = EC_PER_BLOCK[v];
        int blocks = G1_BLOCKS[v] + G2_BLOCKS[v];
        List<byte[]> dataBlocks = new ArrayList<>(), ecBlocks = new ArrayList<>();
        byte[] gen = ReedSolomon.generator(ecLen);
        int k = 0;
        for (int i = 0; i < blocks; i++) {
            int len = G1_DATA[v] + (i < G1_BLOCKS[v] ? 0 : 1);
            byte[] d = new byte[len];
            System.arraycopy(data, k, d, 0, len);
            k += len;
            dataBlocks.add(d);
            ecBlocks.add(ReedSolomon.remainder(d, gen));
        }
        byte[] out = new byte[TOTAL[v]];
        int o = 0;
        for (int i = 0; i < G1_DATA[v] + 1; i++) {
            for (byte[] d : dataBlocks) if (i < d.length) out[o++] = d[i];
        }
        for (int i = 0; i < ecLen; i++) for (byte[] e : ecBlocks) out[o++] = e[i];
        return out;
    }

    // ── layout ────────────────────────────────────────────────────────────

    private static void set(boolean[][] g, boolean[][] fn, int x, int y, boolean dark) { g[y][x] = dark; fn[y][x] = true; }

    static void drawFunctionPatterns(int v, boolean[][] g, boolean[][] fn) {
        int n = g.length;
        for (int i = 0; i < n; i++) { set(g, fn, 6, i, i % 2 == 0); set(g, fn, i, 6, i % 2 == 0); }   // timing
        finder(g, fn, 3, 3); finder(g, fn, n - 4, 3); finder(g, fn, 3, n - 4);
        int[] pos = ALIGN[v];
        for (int i = 0; i < pos.length; i++) for (int j = 0; j < pos.length; j++) {
            if ((i == 0 && j == 0) || (i == 0 && j == pos.length - 1) || (i == pos.length - 1 && j == 0)) continue;
            for (int dy = -2; dy <= 2; dy++) for (int dx = -2; dx <= 2; dx++) {
                set(g, fn, pos[i] + dx, pos[j] + dy, Math.max(Math.abs(dx), Math.abs(dy)) != 1);
            }
        }
        drawFormat(0, g, fn);                                       // reserve format areas (overwritten later)
        if (v >= 7) {
            int bits = versionBits(v);
            for (int i = 0; i < 18; i++) {
                boolean dark = ((bits >>> i) & 1) != 0;
                int a = n - 11 + i % 3, b = i / 3;
                set(g, fn, a, b, dark); set(g, fn, b, a, dark);
            }
        }
    }

    private static void finder(boolean[][] g, boolean[][] fn, int cx, int cy) {
        int n = g.length;
        for (int dy = -4; dy <= 4; dy++) for (int dx = -4; dx <= 4; dx++) {
            int x = cx + dx, y = cy + dy;
            if (x < 0 || y < 0 || x >= n || y >= n) continue;
            int d = Math.max(Math.abs(dx), Math.abs(dy));
            set(g, fn, x, y, d != 2 && d != 4);
        }
    }

    static int formatBits(int mask) {
        int data = (0b00 << 3) | mask;                              // level M = 00
        int rem = data;
        for (int i = 0; i < 10; i++) rem = (rem << 1) ^ ((rem >>> 9) * 0x537);
        return ((data << 10) | rem) ^ 0x5412;
    }

    static int versionBits(int v) {
        int rem = v;
        for (int i = 0; i < 12; i++) rem = (rem << 1) ^ ((rem >>> 11) * 0x1F25);
        return (v << 12) | rem;
    }

    static void drawFormat(int mask, boolean[][] g, boolean[][] fn) {
        int bits = formatBits(mask), n = g.length;
        for (int i = 0; i <= 5; i++) set(g, fn, 8, i, bit(bits, i));
        set(g, fn, 8, 7, bit(bits, 6));
        set(g, fn, 8, 8, bit(bits, 7));
        set(g, fn, 7, 8, bit(bits, 8));
        for (int i = 9; i < 15; i++) set(g, fn, 14 - i, 8, bit(bits, i));
        for (int i = 0; i < 8; i++) set(g, fn, n - 1 - i, 8, bit(bits, i));
        for (int i = 8; i < 15; i++) set(g, fn, 8, n - 15 + i, bit(bits, i));
        set(g, fn, 8, n - 8, true);                                  // the dark module
    }

    private static boolean bit(int x, int i) { return ((x >>> i) & 1) != 0; }

    static void drawCodewords(byte[] data, boolean[][] g, boolean[][] fn) {
        int n = g.length, i = 0;
        for (int right = n - 1; right >= 1; right -= 2) {
            if (right == 6) right = 5;
            for (int vert = 0; vert < n; vert++) {
                for (int j = 0; j < 2; j++) {
                    int x = right - j;
                    boolean upward = ((right + 1) & 2) == 0;
                    int y = upward ? n - 1 - vert : vert;
                    if (!fn[y][x] && i < data.length * 8) {
                        g[y][x] = bit(data[i >>> 3], 7 - (i & 7));
                        i++;
                    }
                }
            }
        }
    }

    static void applyMask(int m, boolean[][] g, boolean[][] fn) {
        int n = g.length;
        for (int y = 0; y < n; y++) for (int x = 0; x < n; x++) {
            if (fn[y][x]) continue;
            boolean flip = switch (m) {
                case 0 -> (x + y) % 2 == 0;
                case 1 -> y % 2 == 0;
                case 2 -> x % 3 == 0;
                case 3 -> (x + y) % 3 == 0;
                case 4 -> (x / 3 + y / 2) % 2 == 0;
                case 5 -> x * y % 2 + x * y % 3 == 0;
                case 6 -> (x * y % 2 + x * y % 3) % 2 == 0;
                default -> ((x + y) % 2 + x * y % 3) % 2 == 0;
            };
            if (flip) g[y][x] = !g[y][x];
        }
    }

    /** The four penalty rules of ISO/IEC 18004 §7.8.3. */
    static long penalty(boolean[][] g) {
        int n = g.length;
        long p = 0;
        for (int pass = 0; pass < 2; pass++) {
            for (int a = 0; a < n; a++) {
                int run = 1;
                for (int b = 1; b < n; b++) {
                    boolean cur = pass == 0 ? g[a][b] : g[b][a], prev = pass == 0 ? g[a][b - 1] : g[b - 1][a];
                    if (cur == prev) { run++; if (b == n - 1 && run >= 5) p += run - 2; }
                    else { if (run >= 5) p += run - 2; run = 1; }
                }
                for (int b = 0; b + 10 < n; b++) {
                    if (finderLike(g, a, b, pass == 0)) p += 40;
                }
            }
        }
        for (int y = 0; y < n - 1; y++) for (int x = 0; x < n - 1; x++) {
            boolean c = g[y][x];
            if (c == g[y][x + 1] && c == g[y + 1][x] && c == g[y + 1][x + 1]) p += 3;
        }
        int dark = 0;
        for (boolean[] row : g) for (boolean d : row) if (d) dark++;
        int total = n * n;
        int k = (Math.abs(dark * 20 - total * 10) + total - 1) / total - 1;
        p += Math.max(0, k) * 10L;
        return p;
    }

    private static final boolean[] PAT1 = {true, false, true, true, true, false, true, false, false, false, false};
    private static final boolean[] PAT2 = {false, false, false, false, true, false, true, true, true, false, true};

    private static boolean finderLike(boolean[][] g, int a, int b, boolean horizontal) {
        boolean m1 = true, m2 = true;
        for (int i = 0; i < 11; i++) {
            boolean v = horizontal ? g[a][b + i] : g[b + i][a];
            if (v != PAT1[i]) m1 = false;
            if (v != PAT2[i]) m2 = false;
        }
        return m1 || m2;
    }

    // ── rendering ─────────────────────────────────────────────────────────

    /** SVG with a 4-module quiet zone; Oxford blue on white (never yellow). */
    public String toSvg(int moduleSize) {
        int border = 4, dim = (size + border * 2) * moduleSize;
        StringBuilder path = new StringBuilder();
        for (int y = 0; y < size; y++) for (int x = 0; x < size; x++) {
            if (modules[y][x]) path.append('M').append((x + border) * moduleSize).append(',').append((y + border) * moduleSize)
                    .append('h').append(moduleSize).append('v').append(moduleSize).append("h-").append(moduleSize).append('z');
        }
        return "<svg xmlns=\"http://www.w3.org/2000/svg\" viewBox=\"0 0 " + dim + " " + dim + "\" width=\"" + dim + "\" height=\""
                + dim + "\" shape-rendering=\"crispEdges\"><rect width=\"100%\" height=\"100%\" fill=\"#FFFFFF\"/><path fill=\"#002147\" d=\""
                + path + "\"/></svg>";
    }

    public java.awt.image.BufferedImage toImage(int moduleSize) {
        int border = 4, dim = (size + border * 2) * moduleSize;
        java.awt.image.BufferedImage img = new java.awt.image.BufferedImage(dim, dim, java.awt.image.BufferedImage.TYPE_INT_RGB);
        for (int y = 0; y < dim; y++) for (int x = 0; x < dim; x++) {
            int mx = x / moduleSize - border, my = y / moduleSize - border;
            boolean dark = mx >= 0 && my >= 0 && mx < size && my < size && modules[my][mx];
            img.setRGB(x, y, dark ? 0x002147 : 0xFFFFFF);
        }
        return img;
    }

    // ── helpers ───────────────────────────────────────────────────────────

    static final class BitBuffer {
        private final List<Boolean> bits = new ArrayList<>();
        void append(int value, int len) { for (int i = len - 1; i >= 0; i--) bits.add(((value >>> i) & 1) != 0); }
        int length() { return bits.size(); }
        byte[] toBytes() {
            byte[] out = new byte[bits.size() / 8];
            for (int i = 0; i < bits.size(); i++) if (bits.get(i)) out[i >>> 3] |= (byte) (0x80 >>> (i & 7));
            return out;
        }
    }

    /** Reed–Solomon over GF(256) with the QR polynomial 0x11D. */
    static final class ReedSolomon {
        static byte[] generator(int degree) {
            byte[] r = new byte[degree];
            r[degree - 1] = 1;
            int root = 1;
            for (int i = 0; i < degree; i++) {
                for (int j = 0; j < r.length; j++) {
                    r[j] = (byte) multiply(r[j] & 0xff, root);
                    if (j + 1 < r.length) r[j] ^= r[j + 1];
                }
                root = multiply(root, 0x02);
            }
            return r;
        }

        static byte[] remainder(byte[] data, byte[] gen) {
            byte[] r = new byte[gen.length];
            for (byte b : data) {
                int factor = (b ^ r[0]) & 0xff;
                System.arraycopy(r, 1, r, 0, r.length - 1);
                r[r.length - 1] = 0;
                for (int i = 0; i < r.length; i++) r[i] ^= (byte) multiply(gen[i] & 0xff, factor);
            }
            return r;
        }

        static int multiply(int x, int y) {
            int z = 0;
            for (int i = 7; i >= 0; i--) {
                z = (z << 1) ^ ((z >>> 7) * 0x11D);
                z ^= ((y >>> i) & 1) * x;
            }
            return z & 0xff;
        }
    }
}
