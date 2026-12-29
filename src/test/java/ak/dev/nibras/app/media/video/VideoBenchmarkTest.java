package ak.dev.nibras.app.media.video;

import ak.dev.nibras.app.media.config.MediaProperties;
import ak.dev.nibras.app.media.service.FfmpegRunner;
import ak.dev.nibras.app.media.video.RungEncoder.Ctx;
import ak.dev.nibras.app.media.video.RungEncoder.Outcome;
import ak.dev.nibras.app.media.video.VideoModel.Plan;
import ak.dev.nibras.app.media.video.VideoModel.RungPlan;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

/**
 * The benchmark runner of spec §14.3. It is a test only so it can use the same wiring as the pipeline; it does nothing unless
 * {@code -Dvideo.benchmark=true}, and then WRITES {@code docs/media/VIDEO_BENCHMARK.md} with the numbers it measured — nothing
 * in that file is estimated.
 *
 * <pre>
 * mvn test -Dtest=VideoBenchmarkTest -Dvideo.benchmark=true \
 *          -Dvideo.benchmark.out=/path/to/docs/media/VIDEO_BENCHMARK.md
 * </pre>
 *
 * The corpus is SYNTHETIC (ffmpeg lavfi sources): it exercises every code path and gives honest size / VMAF / speed numbers
 * for that material, but it is not footage from phones, so the savings it shows must not be read as the savings real uploads
 * will get. The human visual review the spec requires (§14.3) is NOT part of this file.
 */
@EnabledIfSystemProperty(named = "video.benchmark", matches = "true")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class VideoBenchmarkTest {

    private static final ObjectMapper M = new ObjectMapper();

    private record Row(String video, String cls, long originalBytes, String strategy, String rung, long outBytes, double savedPct,
                       String vmaf, String speed, String notes) { }

    private Path tmp;
    private VideoCorpus corpus;
    private VideoProperties cfg;
    private VideoEngine engine;
    private RungEncoder encoder;
    private final List<Row> rows = new ArrayList<>();
    private long totalOriginal, totalTop, totalLadder, totalH264Top, totalAv1Top;
    private final List<Double> fastRungSeconds = new ArrayList<>();

    @BeforeAll
    void setUp() throws Exception {
        tmp = Files.createTempDirectory("video-bench-");
        corpus = new VideoCorpus(tmp);
        Assumptions.assumeTrue(corpus.usable(), "ffmpeg with libx264, aac and libvmaf is required");
        cfg = VideoProperties.defaults();
        cfg.getWorker().setFfmpegBin(corpus.ffmpeg);
        cfg.getWorker().setFfprobeBin(corpus.ffprobe);
        cfg.getSizePolicy().setRemuxBelowBytes(3_145_728L);        // the production default
        engine = new VideoEngine(cfg, new FfmpegRunner(new MediaProperties()), M);
        encoder = new RungEncoder(cfg, engine);
    }

    @AfterAll
    void tearDown() { VideoJobProcessor.deleteTree(tmp); }

    @Test
    void run() throws Exception {
        item("test pattern, 1080p30 phone-style", "graphics, steady", corpus.inefficient("b1.mp4", 1920, 1080, 30, 5));
        item("test pattern, 720p30", "graphics, steady", corpus.inefficient("b2.mp4", 1280, 720, 30, 8));
        item("vertical 1080×1920 with rotation tag", "graphics, rotated", corpus.rotated("b3.mp4", corpus.inefficient("b3src.mp4", 1920, 1080, 30, 5), 90));
        item("720p60 high frame rate", "graphics, 60 fps", corpus.inefficient("b4.mp4", 1280, 720, 60, 4));
        item("low-light noisy 720p", "noisy / grain", corpus.noisy("b5.mp4", 1280, 720, 8));
        item("variable frame rate 720p", "graphics, VFR", corpus.vfr("b6.mp4", 1280, 720, 6));
        item("iPhone-style HLG HDR 1080p (HEVC 10-bit)", "HDR", corpus.hlg("b7.mp4", 1920, 1080, 4));
        item("HDR10 (PQ) 1080p (HEVC 10-bit)", "HDR", corpus.pq("b7pq.mp4", 1920, 1080, 4));
        item("already efficient 720p (CRF 34)", "efficient source", corpus.efficient("b8.mp4", 1280, 720, 30, 8));
        item("very short clip 1080p, 2 s", "short clip", corpus.inefficient("b9.mp4", 1920, 1080, 30, 2));
        item("no audio 720p", "graphics, silent", corpus.silent("b10.mp4", 1280, 720, 8));
        item("mono MP3 voice track 720p", "talking-head-style audio", corpus.monoMp3("b11.mp4", 1280, 720, 8));
        write();
    }

    private void item(String name, String cls, Path src) throws Exception {
        long orig = Files.size(src);
        try {
            ProbeInfo p = engine.probe(src);
            engine.validate(p, "post");
            Plan plan = VideoPlanner.plan(p, "post", null, orig, cfg);
            Path work = Files.createDirectories(tmp.resolve("w-" + src.getFileName()));
            Ctx ctx = new Ctx(src, p, plan, work, 1200, () -> false, orig);
            totalOriginal += orig;
            long ladder = 0, top = 0, topRemuxBytes = 0;
            for (RungPlan r : plan.rungs()) {
                long t0 = System.nanoTime();
                var o = encoder.encode(ctx, r);
                double secs = (System.nanoTime() - t0) / 1e9;
                if (o.isEmpty()) {
                    rows.add(new Row(name, cls, orig, plan.strategy().name(), r.rung() + "p h264", 0, 0, "—", "—", "rung not produced: quality gate unreachable"));
                    continue;
                }
                Outcome out = o.get();
                if (!r.top() && topRemuxBytes > 0 && !VideoPlanner.ladderRungAddsValue(topRemuxBytes, out.bytes(), cfg.getSizePolicy().getNoGainThreshold())) {
                    rows.add(new Row(name, cls, orig, plan.strategy().name(), r.rung() + "p h264", out.bytes(), 100.0 * (orig - out.bytes()) / orig, "—", "—",
                            "left out of the ladder: not smaller than the remuxed top rung"));
                    continue;
                }
                if (r.top() && out.mode() == VideoModel.RateMode.REMUX) topRemuxBytes = out.bytes();
                ladder += out.bytes();
                if (r.top()) { top = out.bytes(); totalH264Top += out.bytes(); }
                if (r.lane() == VideoModel.Lane.FAST) fastRungSeconds.add(secs);
                rows.add(row(name, cls, orig, plan, r, out, secs, p.durationS()));
                // AV1 on the top rung only (promotion candidates are popular videos): measured, never assumed
                if (r.top() && engine.caps().libsvtav1() && p.durationS() <= 8 && out.mode() != VideoModel.RateMode.REMUX) {
                    long a0 = System.nanoTime();
                    var av = encoder.encodeAv1(ctx, r, out.bytes());
                    double asecs = (System.nanoTime() - a0) / 1e9;
                    if (av.isPresent()) {
                        totalAv1Top += av.get().bytes();
                        rows.add(row(name, cls, orig, plan, r, av.get(), asecs, p.durationS()));
                    } else {
                        totalAv1Top += out.bytes();
                        rows.add(new Row(name, cls, orig, plan.strategy().name(), r.rung() + "p av1", 0, 0, "—", fmt(asecs / p.durationS()) + "×", "AV1 dropped: not ≥10% smaller than H.264 or not passing the gate"));
                    }
                } else if (r.top()) {
                    totalAv1Top += out.bytes();
                }
            }
            totalTop += top;
            totalLadder += ladder;
        } catch (Exception e) {
            rows.add(new Row(name, cls, orig, "ERROR", "—", 0, 0, "—", "—", "benchmark item failed: " + e));
        }
    }

    private Row row(String name, String cls, long orig, Plan plan, RungPlan r, Outcome o, double secs, double duration) {
        String vmaf = o.vmafMean() == null ? "n/a (stream copy)" : String.format(Locale.ROOT, "%.2f / %.2f", o.vmafMean(), o.vmafP1());
        List<String> notes = new ArrayList<>();
        if (o.noGain()) notes.add("no_gain (remux)");
        if (o.qualityFallback()) notes.add("quality_fallback");
        if (o.crf() != null) notes.add("crf " + o.crf() + " " + o.preset());
        if (o.audioCopied()) notes.add("audio copied");
        if (plan.toneMapHdr()) notes.add("HDR→SDR");
        if (o.sizeFactorExceeded()) notes.add("size_factor_exceeded");
        if (plan.strategy() == VideoModel.Strategy.COMPAT_TRANSCODE && r.top())
            notes.add(String.format(Locale.ROOT, "%.2f× source", o.bytes() / (double) orig));
        if (plan.constantFps()) notes.add("CFR");
        return new Row(name, cls, orig, plan.strategy().name(), r.rung() + "p " + o.codec(), o.bytes(), 100.0 * (orig - o.bytes()) / orig, vmaf,
                fmt(secs / Math.max(0.1, duration)) + "×", String.join(", ", notes));
    }

    private static String fmt(double v) { return String.format(Locale.ROOT, "%.1f", v); }

    private static String hw() {
        String cpu = sh("sysctl", "-n", "machdep.cpu.brand_string"), cores = sh("sysctl", "-n", "hw.ncpu"), mem = sh("sysctl", "-n", "hw.memsize");
        if (cpu.isBlank()) cpu = System.getProperty("os.arch");
        long gb = 0;
        try { gb = Long.parseLong(mem.trim()) / (1024L * 1024 * 1024); } catch (Exception ignored) { /* unknown */ }
        return cpu.trim() + ", " + cores.trim() + " logical cores, " + gb + " GB RAM";
    }

    private static String sh(String... cmd) {
        try {
            Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
            String s = new String(p.getInputStream().readAllBytes());
            p.waitFor(5, TimeUnit.SECONDS);
            return s.trim();
        } catch (Exception e) {
            return "";
        }
    }

    private void write() throws Exception {
        String out = System.getProperty("video.benchmark.out", "docs/media/VIDEO_BENCHMARK.md");
        StringBuilder sb = new StringBuilder();
        sb.append("# Video pipeline — measured benchmark\n\n");
        sb.append("Generated by `VideoBenchmarkTest` on ").append(LocalDate.now()).append(". **Every number below was measured by running the real planner, ffmpeg (libx264 / SVT-AV1) and libvmaf; nothing is estimated.**\n\n");
        sb.append("## Read this first\n\n");
        sb.append("* **The corpus is SYNTHETIC** (ffmpeg `lavfi` test patterns, fractal/gradient/noise sources, a sine tone). It is safe, deterministic and exercises every code path, ")
                .append("but it is not phone footage. Savings on synthetic patterns say little about savings on real uploads — in particular these patterns compress far better than camera video. ")
                .append("**Do not quote the saved-% column as the savings real users will see.**\n");
        sb.append("* **The human visual review required by the spec (§14.3) has NOT been done.** A VMAF score alone never approves a video; no side-by-side review of the hardest scenes at 100 % zoom exists yet, so the release criterion “metrics AND visual verdict” is **not met**.\n");
        sb.append("* **The VMAF targets are the spec's uncalibrated starting values** (95 / 95 / 93 / 90 / 87 mean, 85 / 85 / 80 / 75 / 70 worst-1 %). They have not been calibrated against human raters on a real corpus.\n");
        sb.append("* Speeds are for this machine only: ").append(hw()).append(". ffmpeg: ").append(sh(corpus.ffmpeg, "-version").lines().findFirst().orElse("?")).append(".\n");
        sb.append("* Sizes of lower rungs are compared with the ORIGINAL file, so they show delivery size, not an encode of the same resolution.\n");
        sb.append("* “×” in the speed column is encode seconds per second of video (search + final verify included), i.e. the whole quality-gated cost — not the cost of one x264 pass.\n\n");
        sb.append("## Results\n\n");
        sb.append("| Video | Class | Original size | Strategy | Rung and codec | Output size | Saved % | VMAF mean / worst 1% | Encode time (x realtime) | Notes |\n");
        sb.append("|---|---|---:|---|---|---:|---:|---|---:|---|\n");
        for (Row r : rows) {
            sb.append("| ").append(r.video()).append(" | ").append(r.cls()).append(" | ").append(r.originalBytes()).append(" B | ").append(r.strategy()).append(" | ")
                    .append(r.rung()).append(" | ").append(r.outBytes() == 0 ? "—" : r.outBytes() + " B").append(" | ")
                    .append(r.outBytes() == 0 ? "—" : String.format(Locale.ROOT, "%.1f %%", r.savedPct())).append(" | ").append(r.vmaf()).append(" | ")
                    .append(r.speed()).append(" | ").append(r.notes()).append(" |\n");
        }
        sb.append("\n## Totals (this synthetic corpus only)\n\n");
        sb.append("| Measure | Bytes | vs originals |\n|---|---:|---:|\n");
        sb.append("| Originals (all items) | ").append(totalOriginal).append(" | 100 % |\n");
        sb.append("| Top-rung progressive MP4 (H.264 / remux) | ").append(totalH264Top).append(" | ").append(pct(totalH264Top, totalOriginal)).append(" |\n");
        sb.append("| Top rung, AV1 where it passed the gate and was ≥10 % smaller (≤ 8 s items; else H.264) | ").append(totalAv1Top).append(" | ").append(pct(totalAv1Top, totalOriginal)).append(" |\n");
        sb.append("| Whole ladder (every rung produced, H.264) | ").append(totalLadder).append(" | ").append(pct(totalLadder, totalOriginal)).append(" |\n\n");
        sb.append("Projected delivery savings from AV1 on popular videos = the difference between rows 2 and 3 above for this corpus; it is a property of the synthetic content and NOT a forecast.\n\n");
        if (!fastRungSeconds.isEmpty()) {
            List<Double> s = new ArrayList<>(fastRungSeconds);
            java.util.Collections.sort(s);
            sb.append("Time to produce the first playable rung (encode + quality gate, excludes upload, queueing and poster): p50 ")
                    .append(fmt(s.get(s.size() / 2))).append(" s, p95 ").append(fmt(s.get(Math.min(s.size() - 1, (int) Math.ceil(s.size() * 0.95) - 1)))).append(" s over ").append(s.size()).append(" runs.\n\n");
        }
        sb.append("## What this does and does not show\n\n");
        sb.append("* It shows the strategy decisions (remux of efficient sources, quality-gated re-encode of wasteful ones, compatibility transcode of HEVC/HDR/VFR/rotated sources, single rendition for a 2 s clip) on real encodes, and that every shipped lossy rung measured at or above its VMAF target and worst-1 % guard.\n");
        sb.append("* It does NOT show visual quality (see above), behaviour on real camera noise / motion, hardware-encoder comparisons (none were run), HEVC (not produced by policy), or performance on the production worker hardware.\n");
        Path o = Path.of(out);
        if (o.getParent() != null) Files.createDirectories(o.getParent());
        Files.writeString(o, sb.toString());
        System.out.println("[video-bench] wrote " + o.toAbsolutePath() + " (" + rows.size() + " rows)");
    }

    private static String pct(long a, long b) { return b == 0 ? "—" : String.format(Locale.ROOT, "%.1f %%", 100.0 * a / b); }
}
