package ak.dev.nibras.app.media.video;

import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Locale;

/**
 * HDR → SDR BT.709 tone mapping as a 3D LUT, for ffmpeg builds without libzimg ({@code zscale}).
 *
 * <p>Without zscale there is no way to linearise PQ/HLG inside a filter graph ({@code colorspace} cannot do SMPTE 2084 or
 * ARIB B67, and {@code tonemap} works on linear light). A 3D LUT sidesteps that: the whole colour transform is folded into a
 * table indexed by the <i>encoded</i> BT.2020 RGB value, and {@code lut3d} (tetrahedral interpolation, 16-bit) applies it.
 * The table is generated here, deterministically, from the published transfer functions:</p>
 * <ol>
 *   <li>signal → display light: SMPTE ST 2084 EOTF (PQ), or ARIB STD-B67 inverse OETF + the BT.2100 HLG OOTF at a
 *       1000-nit reference display (HLG);</li>
 *   <li>nits → units of HDR diffuse white (203 nits, BT.2408), so ordinary content lands where SDR content does;</li>
 *   <li>BT.2020 → BT.709 primaries (linear);</li>
 *   <li>luminance-preserving highlight roll-off — a Möbius shoulder (the family ffmpeg's {@code tonemap=mobius} and mpv use):
 *       identity below the knee, a smooth shoulder reaching 1.0 at the signal peak — applied to luminance and the colour scaled with it, so highlights
 *       keep their hue instead of clipping per channel; out-of-gamut colour is desaturated toward its luminance, not clamped;</li>
 *   <li>BT.709 OETF.</li>
 * </ol>
 *
 * <p>Limits, stated plainly: the peak is assumed (1000 nits) rather than read from the mastering-display / MaxCLL
 * metadata; dynamic metadata (HDR10+, Dolby Vision RPU) is ignored (Dolby Vision profile 8.4 / HLG base layers are
 * handled as the HLG they carry); the LUT has 65 nodes per axis, which is plenty for gradients in 10-bit sources
 * (error measured in {@code HdrToneMapTest}) but is not a substitute for a libplacebo-quality mapper.</p>
 */
public final class HdrLut {

    private HdrLut() { }

    public enum Kind { PQ, HLG }

    public static final int SIZE = 65;
    public static final double DIFFUSE_WHITE_NITS = 203.0;
    public static final double PEAK_NITS = 1000.0;
    /** Mobius knee: identity below this fraction of SDR white (same default as ffmpeg's tonemap=mobius:param). */
    static final double KNEE = 0.3;

    /** Writes (or reuses) {@code pq.cube} / {@code hlg.cube} in {@code dir}; safe to call concurrently (atomic rename). */
    public static Path ensure(Path dir, Kind kind) throws IOException {
        Files.createDirectories(dir);
        Path out = dir.resolve(kind.name().toLowerCase(Locale.ROOT) + "-v1-" + SIZE + ".cube");
        if (Files.isRegularFile(out) && Files.size(out) > 0) return out;
        Path tmp = Files.createTempFile(dir, "lut", ".part");
        try (BufferedWriter w = Files.newBufferedWriter(tmp, StandardCharsets.US_ASCII)) {
            w.write("TITLE \"nibras " + kind + " to BT.709 SDR v1\"\n");
            w.write("LUT_3D_SIZE " + SIZE + "\n");
            w.write("DOMAIN_MIN 0.0 0.0 0.0\nDOMAIN_MAX 1.0 1.0 1.0\n");
            double[] rgb = new double[3];
            StringBuilder sb = new StringBuilder(64);
            for (int b = 0; b < SIZE; b++) for (int g = 0; g < SIZE; g++) for (int r = 0; r < SIZE; r++) {   // red varies fastest
                map(kind, r / (double) (SIZE - 1), g / (double) (SIZE - 1), b / (double) (SIZE - 1), rgb);
                sb.setLength(0);
                sb.append(String.format(Locale.ROOT, "%.6f %.6f %.6f%n", rgb[0], rgb[1], rgb[2]));
                w.write(sb.toString());
            }
        }
        Files.move(tmp, out, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        return out;
    }

    /**
     * The transform itself: encoded BT.2020 RGB (0..1, full range) → encoded BT.709 RGB (0..1). Public so tests can compare
     * what ffmpeg produced with the analytic answer.
     */
    public static void map(Kind kind, double er, double eg, double eb, double[] out) {
        double r, g, b;                                              // display light, nits, BT.2020 primaries
        if (kind == Kind.PQ) {
            r = pqEotf(er) * 10000.0; g = pqEotf(eg) * 10000.0; b = pqEotf(eb) * 10000.0;
        } else {
            double rs = hlgInverseOetf(er), gs = hlgInverseOetf(eg), bs = hlgInverseOetf(eb);
            double ys = 0.2627 * rs + 0.6780 * gs + 0.0593 * bs;
            double k = PEAK_NITS * Math.pow(Math.max(ys, 0), 0.2);   // OOTF, system gamma 1.2 at 1000 nits
            r = k * rs; g = k * gs; b = k * bs;
        }
        r /= DIFFUSE_WHITE_NITS; g /= DIFFUSE_WHITE_NITS; b /= DIFFUSE_WHITE_NITS;
        // BT.2020 → BT.709 (linear)
        double R = 1.6605 * r - 0.5876 * g - 0.0728 * b;
        double G = -0.1246 * r + 1.1329 * g - 0.0083 * b;
        double B = -0.0182 * r - 0.1006 * g + 1.1187 * b;
        R = Math.max(R, 0); G = Math.max(G, 0); B = Math.max(B, 0);   // wide-gamut colours outside 709 (below) are folded in by the desaturation
        double y = 0.2126 * R + 0.7152 * G + 0.0722 * B;
        if (y > 1e-9) {
            double s = mobius(y, PEAK_NITS / DIFFUSE_WHITE_NITS) / y;
            R *= s; G *= s; B *= s;
            double max = Math.max(R, Math.max(G, B));
            if (max > 1.0) {                                         // keep hue: pull toward the (already mapped) luminance
                double ym = y * s;
                double t = ym >= 1.0 ? 0 : (1.0 - ym) / (max - ym);
                R = ym + (R - ym) * t; G = ym + (G - ym) * t; B = ym + (B - ym) * t;
            }
        }
        out[0] = oetf709(clamp01(R)); out[1] = oetf709(clamp01(G)); out[2] = oetf709(clamp01(B));
    }

    /**
     * Möbius shoulder: identity up to {@link #KNEE}, then {@code j + u / (1 + c·u)} with {@code u = x − j}. Derived so that
     * f(j) = j, f′(j) = 1 (no visible kink where the shoulder starts) and f(peak) = 1 (the brightest signal lands exactly on
     * SDR white): {@code c = (peak − 1) / ((1 − j)(peak − j))}. Monotonic, smooth, one parameter.
     */
    static double mobius(double in, double peak) {
        double j = KNEE;
        if (peak <= 1.0) return Math.min(in, 1.0);
        if (in <= j) return in;
        double c = (peak - 1.0) / ((1.0 - j) * (peak - j));
        double u = in - j;
        return j + u / (1.0 + c * u);
    }

    static double pqEotf(double e) {
        double m1 = 2610.0 / 16384.0, m2 = 2523.0 / 4096.0 * 128.0, c1 = 3424.0 / 4096.0, c2 = 2413.0 / 4096.0 * 32.0, c3 = 2392.0 / 4096.0 * 32.0;
        double p = Math.pow(Math.max(e, 0), 1.0 / m2);
        return Math.pow(Math.max(p - c1, 0) / (c2 - c3 * p), 1.0 / m1);
    }

    static double hlgInverseOetf(double e) {
        double a = 0.17883277, b = 1 - 4 * a, c = 0.5 - a * Math.log(4 * a);
        return e <= 0.5 ? e * e / 3.0 : (Math.exp((e - c) / a) + b) / 12.0;
    }

    static double oetf709(double l) { return l < 0.018 ? 4.5 * l : 1.099 * Math.pow(l, 0.45) - 0.099; }

    private static double clamp01(double v) { return v < 0 ? 0 : Math.min(v, 1); }
}
