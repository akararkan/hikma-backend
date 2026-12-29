package ak.dev.nibras.app.media.video;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * HDR → SDR BT.709 on a ffmpeg WITHOUT zscale (spec §8, acceptance #13), checked against known pixel values rather than by
 * eye: synthetic PQ and HLG ramps and a saturated patch are pushed through the real {@code lut3d} chain and compared with
 * the analytic answer of {@link HdrLut}. That proves the plumbing (BT.2020 matrix, limited range, 16-bit path, LUT lookup,
 * BT.709 output matrix) and the sanity properties the spec lists: no clipping, no washout, neutral stays neutral.
 */
class HdrToneMapTest {

    private static final String FF = VideoCorpus.which("ffmpeg");
    @TempDir static Path dir;
    private static boolean lut;

    @BeforeAll
    static void probe() throws Exception {
        Assumptions.assumeTrue(FF != null, "ffmpeg not installed");
        lut = run(List.of(FF, "-hide_banner", "-filters")).contains(" lut3d ");
        Assumptions.assumeTrue(lut, "this ffmpeg has no lut3d");
    }

    private static String run(List<String> cmd) throws Exception {
        Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes());
        if (p.waitFor() != 0) throw new AssertionError(cmd + "\n" + out);
        return out;
    }

    private static List<String> tags(HdrLut.Kind k) {
        return List.of("-colorspace", "bt2020nc", "-color_primaries", "bt2020", "-color_trc", k == HdrLut.Kind.PQ ? "smpte2084" : "arib-std-b67", "-color_range", "tv");
    }

    /** A 10-bit limited-range test frame (lossless ffv1 so the pixels are exactly what geq wrote), tagged as HDR. */
    private static Path frame(String name, HdrLut.Kind k, String lum, String cb, String cr) throws Exception {
        Path out = dir.resolve(name + ".mkv");
        List<String> c = new ArrayList<>(List.of(FF, "-hide_banner", "-loglevel", "error", "-y", "-f", "lavfi", "-i",
                "color=c=black:s=1280x64:r=1:d=1,format=yuv420p10le,geq=lum='" + lum + "':cb='" + cb + "':cr='" + cr + "'"));
        c.addAll(List.of("-frames:v", "1", "-c:v", "ffv1", "-pix_fmt", "yuv420p10le"));
        c.addAll(tags(k));
        c.add(out.toString());
        run(c);
        return out;
    }

    /** Runs the production chain and returns planar 8-bit yuv420p (Y then U then V) of the single frame. */
    private static byte[] tonemap(Path src, HdrLut.Kind k) throws Exception {
        Path cubes = dir.resolve("luts");
        HdrLut.ensure(cubes, HdrLut.Kind.PQ);
        HdrLut.ensure(cubes, HdrLut.Kind.HLG);
        String chain = String.join(",", FfmpegArgs.lutChain(k, cubes.toString())) + ",format=yuv420p";
        Path raw = dir.resolve(src.getFileName() + ".yuv");
        run(List.of(FF, "-hide_banner", "-loglevel", "error", "-y", "-i", src.toString(), "-vf", chain, "-frames:v", "1", "-f", "rawvideo", "-pix_fmt", "yuv420p", raw.toString()));
        return Files.readAllBytes(raw);
    }

    private static final int W = 1280, H = 64;

    private static int y(byte[] f, int x) { return f[(H / 2) * W + x] & 0xff; }
    private static int cb(byte[] f, int x) { return f[W * H + (H / 4) * (W / 2) + x / 2] & 0xff; }
    private static int cr(byte[] f, int x) { return f[W * H + (W / 2) * (H / 2) + (H / 4) * (W / 2) + x / 2] & 0xff; }

    private static double expectedY8(HdrLut.Kind k, double e) {
        double[] o = new double[3];
        HdrLut.map(k, e, e, e, o);
        return 16 + 219 * (0.2126 * o[0] + 0.7152 * o[1] + 0.0722 * o[2]);
    }

    private void rampMatchesAnalyticAnswer(HdrLut.Kind k) throws Exception {
        byte[] out = tonemap(frame("ramp-" + k, k, "64+876*X/W", "512", "512"), k);
        int prev = -1, maxErr = 0, clippedBeforePeak = 0;
        StringBuilder trace = new StringBuilder();
        double sumErr = 0;
        int n = 0;
        for (int x = 8; x < W - 8; x += 4) {
            double e = ((64 + 876.0 * x / W) - 64) / 876.0;
            double want = expectedY8(k, e);
            int got = y(out, x);
            maxErr = Math.max(maxErr, (int) Math.round(Math.abs(got - want)));
            if (Math.abs(got - want) >= 2) trace.append(String.format(Locale.ROOT, " [x=%d e=%.4f want=%.1f got=%d]", x, e, want, got));
            sumErr += Math.abs(got - want); n++;
            assertThat(got).as("monotonic at x=%d", x).isGreaterThanOrEqualTo(prev - 1);     // never inverts (−1: rounding)
            prev = Math.max(prev, got);
            // neutral stays neutral through the whole range
            assertThat(Math.abs(cb(out, x) - 128)).as("Cb at x=%d", x).isLessThanOrEqualTo(2);
            assertThat(Math.abs(cr(out, x) - 128)).as("Cr at x=%d", x).isLessThanOrEqualTo(2);
            if (got >= 235 && e < (k == HdrLut.Kind.PQ ? 0.70 : 0.78)) clippedBeforePeak++;
        }
        System.out.printf(Locale.ROOT, "[HDR %s] ramp: mean |err| %.2f, max |err| %d (8-bit codes)%s%n", k, sumErr / n, maxErr, trace);
        assertThat(maxErr).as("worst deviation from the analytic mapping, 8-bit codes").isLessThanOrEqualTo(3);
        assertThat(sumErr / n).isLessThan(1.0);
        assertThat(clippedBeforePeak).as("highlights below the peak must not be clipped to white").isZero();
    }

    @Test @DisplayName("PQ ramp: every grey level matches the analytic mapping, monotonic, neutral, unclipped")
    void pqRamp() throws Exception { rampMatchesAnalyticAnswer(HdrLut.Kind.PQ); }

    @Test @DisplayName("HLG ramp: every grey level matches the analytic mapping, monotonic, neutral, unclipped")
    void hlgRamp() throws Exception { rampMatchesAnalyticAnswer(HdrLut.Kind.HLG); }

    @Test @DisplayName("no washout: PQ diffuse white (203 nits) lands bright, mid-grey stays mid-grey, black stays black, peak is white")
    void levelsAreSane() throws Exception {
        byte[] out = tonemap(frame("levels", HdrLut.Kind.PQ, "64+876*X/W", "512", "512"), HdrLut.Kind.PQ);
        // PQ code values (normalised signal): 203 nits ≈ 0.5807, 1000 nits ≈ 0.7518, 18 nits ≈ 0.3
        int atDiffuse = y(out, (int) (0.5807 * W)), atPeak = y(out, (int) (0.7518 * W)), atBlack = y(out, 2), atMid = y(out, (int) (0.4 * W));
        System.out.printf(Locale.ROOT, "[HDR PQ] Y8 black=%d midsignal=%d diffuseWhite=%d peak1000nits=%d%n", atBlack, atMid, atDiffuse, atPeak);
        assertThat(atBlack).isBetween(16, 20);
        assertThat(atDiffuse).as("diffuse white must not be dim (washout)").isBetween(185, 232);
        assertThat(atPeak).as("the 1000-nit peak reaches (near) white").isGreaterThanOrEqualTo(228);
        assertThat(atMid).isBetween(60, 150);
    }

    @Test @DisplayName("colour: a saturated patch keeps its hue and chroma direction (PQ and HLG)")
    void saturatedPatch() throws Exception {
        for (HdrLut.Kind k : HdrLut.Kind.values()) {
            // BT.2020 non-constant-luminance YCbCr, 10-bit limited: Y=500 Cb=470 Cr=560 → a moderately saturated warm colour
            byte[] out = tonemap(frame("patch-" + k, k, "500", "470", "560"), k);
            double Y = (500 - 64) / 876.0, Cb = (470 - 512) / 896.0, Cr = (560 - 512) / 896.0;
            double r = Y + 1.4746 * Cr, g = Y - 0.16455 * Cb - 0.57135 * Cr, b = Y + 1.8814 * Cb;
            double[] o = new double[3];
            HdrLut.map(k, r, g, b, o);
            double yy = 0.2126 * o[0] + 0.7152 * o[1] + 0.0722 * o[2];
            double wantY = 16 + 219 * yy, wantCb = 128 + 224 * (o[2] - yy) / 1.8556, wantCr = 128 + 224 * (o[0] - yy) / 1.5748;
            int x = W / 2;
            System.out.printf(Locale.ROOT, "[HDR %s] patch want Y/Cb/Cr %.1f/%.1f/%.1f got %d/%d/%d%n", k, wantY, wantCb, wantCr, y(out, x), cb(out, x), cr(out, x));
            assertThat(Math.abs(y(out, x) - wantY)).as("%s luma", k).isLessThanOrEqualTo(3.5);
            assertThat(Math.abs(cb(out, x) - wantCb)).as("%s Cb", k).isLessThanOrEqualTo(3.5);
            assertThat(Math.abs(cr(out, x) - wantCr)).as("%s Cr", k).isLessThanOrEqualTo(3.5);
            assertThat(cr(out, x)).as("a warm colour stays warm (Cr above neutral)").isGreaterThan(128);
        }
    }

    @Test @DisplayName("the LUT file is deterministic and reused (generated once)")
    void lutIsGeneratedOnce() throws Exception {
        Path a = HdrLut.ensure(dir.resolve("once"), HdrLut.Kind.HLG);
        long t = Files.getLastModifiedTime(a).toMillis();
        Path b = HdrLut.ensure(dir.resolve("once"), HdrLut.Kind.HLG);
        assertThat(b).isEqualTo(a);
        assertThat(Files.getLastModifiedTime(b).toMillis()).isEqualTo(t);
        assertThat(Files.readAllLines(a).get(1)).isEqualTo("LUT_3D_SIZE 65");
    }

    @Test @DisplayName("capability selection: LUT chain when lut3d is present, HLG approximation without, PQ refused without either")
    void chainSelection() {
        var withLut = new FfmpegArgs.Caps(true, true, true, false, true, true, 8, true, "/tmp/luts");
        var none = new FfmpegArgs.Caps(true, true, true, false, true, true, 8);
        ProbeInfo pq = TestProbe.phone().hdr("smpte2084").build();
        ProbeInfo hlg = TestProbe.phone().hdr("arib-std-b67").build();
        assertThat(FfmpegArgs.canToneMap(pq, withLut)).isTrue();
        assertThat(String.join(",", FfmpegArgs.toneMap(pq, withLut))).contains("lut3d=file='/tmp/luts/pq-v1-65.cube'");
        assertThat(String.join(",", FfmpegArgs.toneMap(hlg, withLut))).contains("hlg-v1-65.cube");
        assertThat(FfmpegArgs.canToneMap(pq, none)).isFalse();
        assertThat(FfmpegArgs.toneMap(hlg, none).get(0)).startsWith("colorspace=");
        assertThat(String.join(",", FfmpegArgs.toneMap(pq, withLut))).endsWith("setparams=colorspace=bt709:color_primaries=bt709:color_trc=bt709:range=tv");
        assertThat(FfmpegArgs.escapeFilterValue("/a b/it's")).isEqualTo("/a b/it'\\''s");
    }
}
