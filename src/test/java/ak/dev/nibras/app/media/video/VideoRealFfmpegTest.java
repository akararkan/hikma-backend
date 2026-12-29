package ak.dev.nibras.app.media.video;

import ak.dev.nibras.app.media.config.MediaProperties;
import ak.dev.nibras.app.media.service.FfmpegRunner;
import ak.dev.nibras.app.media.video.RungEncoder.Ctx;
import ak.dev.nibras.app.media.video.RungEncoder.Outcome;
import ak.dev.nibras.app.media.video.VideoModel.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.*;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * The pipeline against the REAL ffmpeg / ffprobe / libvmaf on a synthetic corpus (spec §14.2 "Media correctness",
 * "Quality", "Security"). Skipped — not failed — on a machine without ffmpeg + libvmaf.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class VideoRealFfmpegTest {

    private static final ObjectMapper M = new ObjectMapper();

    Path tmp;
    private VideoCorpus corpus;
    private VideoProperties cfg;
    private VideoEngine engine;
    private RungEncoder encoder;

    @BeforeAll
    void setUp() throws Exception {
        tmp = Files.createTempDirectory("video-test-");
        corpus = new VideoCorpus(tmp);
        Assumptions.assumeTrue(corpus.usable(), "ffmpeg with libx264, aac and libvmaf is required");
        cfg = VideoProperties.defaults();
        cfg.getWorker().setFfmpegBin(corpus.ffmpeg);
        cfg.getWorker().setFfprobeBin(corpus.ffprobe);
        cfg.getSizePolicy().setRemuxBelowBytes(0);               // the corpus files are small: judge them on bits-per-pixel
        engine = new VideoEngine(cfg, new FfmpegRunner(new MediaProperties()), M);
        encoder = new RungEncoder(cfg, engine);
    }

    @AfterAll
    void tearDown() {
        VideoJobProcessor.deleteTree(tmp);
    }

    // ── helpers ───────────────────────────────────────────────────────────────

    private Ctx ctx(Path src, ProbeInfo p, Plan plan, Path work) {
        return new Ctx(src, p, plan, work, 240, () -> false, size(src));
    }

    private Path work(String name) throws Exception { return Files.createDirectories(tmp.resolve("work-" + name)); }

    private static long size(Path p) { try { return Files.size(p); } catch (Exception e) { throw new IllegalStateException(e); } }

    private JsonNode probeOut(Path f) throws Exception { return M.readTree(corpus.probeJson(f)); }

    private static JsonNode stream(JsonNode root, String type) {
        for (JsonNode s : root.path("streams")) if (s.path("codec_type").asText().equals(type)) return s;
        return null;
    }

    private Plan plan(ProbeInfo p, Path src) { return VideoPlanner.plan(p, "post", null, size(src), cfg); }

    // ═════════════════════════════════════════════════════════════════════════
    //  validation by content, hostile files (#16, #17)
    // ═════════════════════════════════════════════════════════════════════════

    @Test @DisplayName("a real file probes and validates")
    void goodFile() {
        Path f = corpus.inefficient("good.mp4", 640, 360, 30, 3);
        ProbeInfo p = engine.probe(f);
        engine.validate(p, "post");
        assertThat(p.vcodec()).isEqualTo("h264");
        assertThat(p.orientedWidth()).isEqualTo(640);
        assertThat(p.fps()).isEqualTo(30.0);
        assertThat(p.hasAudio()).isTrue();
        assertThat(p.durationS()).isBetween(2.9, 3.2);
    }

    @Test @DisplayName("#16 an ffconcat script posing as .mp4 is refused by the demuxer whitelist; no file or URL is read")
    void concatIsRefused() throws Exception {
        Path f = corpus.concatPlaylist("evil-concat.mp4");
        VideoRejectedException e = assertThrows(VideoRejectedException.class, () -> engine.probe(f));
        assertThat(e.videoCode()).isIn(VideoErrorCode.UNSUPPORTED_FORMAT, VideoErrorCode.INVALID_VIDEO);
    }

    @Test @DisplayName("#16 an HLS playlist referencing a local file and a URL is refused")
    void hlsPlaylistIsRefused() throws Exception {
        Path f = corpus.hlsPlaylist("evil-hls.mp4");
        assertThrows(VideoRejectedException.class, () -> engine.probe(f));
    }

    @Test @DisplayName("#17 zero-byte, truncated, extension-mismatch and audio-only files are rejected, never retried")
    void malformedFiles() throws Exception {
        Path ok = corpus.inefficient("ok-src.mp4", 320, 240, 30, 3);
        VideoRejectedException zero = assertThrows(VideoRejectedException.class, () -> engine.probe(corpus.zeroBytes("zero.mp4")));
        assertThat(zero.videoCode()).isEqualTo(VideoErrorCode.INVALID_VIDEO);
        assertThrows(VideoRejectedException.class, () -> engine.probe(corpus.truncated("cut.mp4", ok, 0.25)));
        assertThrows(VideoRejectedException.class, () -> engine.probe(corpus.pngNamedMp4("image-as-video.mp4")));
        Path audio = corpus.audioOnly("audio-only.mp4", 2);
        ProbeInfo p = engine.probe(audio);
        VideoRejectedException a = assertThrows(VideoRejectedException.class, () -> engine.validate(p, "post"));
        assertThat(a.videoCode()).isEqualTo(VideoErrorCode.INVALID_VIDEO);
    }

    @Test @DisplayName("#17 an absurd resolution and a file with too many streams are rejected by content validation")
    void absurdFiles() {
        ProbeInfo big = engine.probe(corpus.absurdResolution("8k.mp4"));
        assertThat(big.width()).isEqualTo(7680);
        assertThrows(VideoRejectedException.class, () -> engine.validate(big, "post"));
        ProbeInfo many = engine.probe(corpus.manyStreams("many.mkv", 20));
        assertThat(many.totalStreams()).isGreaterThan(cfg.getLimits().getMaxStreams());
        assertThrows(VideoRejectedException.class, () -> engine.validate(many, "post"));
    }

    @Test @DisplayName("a video longer than its use case allows is rejected with DURATION_TOO_LONG")
    void durationCap() {
        Path f = corpus.inefficient("long.mp4", 320, 240, 10, 8);
        ProbeInfo p = engine.probe(f);
        cfg.getUseCases().get("story").setMaxDurationS(5);
        VideoRejectedException e = assertThrows(VideoRejectedException.class, () -> engine.validate(p, "story"));
        assertThat(e.videoCode()).isEqualTo(VideoErrorCode.DURATION_TOO_LONG);
        cfg.getUseCases().get("story").setMaxDurationS(60);
    }

    // ═════════════════════════════════════════════════════════════════════════
    //  quality-gated encoding (#7, #8, #12)
    // ═════════════════════════════════════════════════════════════════════════

    @Test @DisplayName("#7 an inefficient source: smaller output, VMAF at or above target, worst-1% above the guard")
    void inefficientSourceShrinksWithinTheGate() throws Exception {
        Path src = corpus.inefficient("ineff.mp4", 640, 360, 30, 5);
        ProbeInfo p = engine.probe(src);
        Plan plan = plan(p, src);
        assertThat(plan.strategy()).isEqualTo(Strategy.QUALITY_REENCODE);
        Optional<Outcome> o = encoder.encode(ctx(src, p, plan, work("ineff")), plan.top());
        assertThat(o).isPresent();
        Outcome out = o.get();
        assertThat(out.mode()).isEqualTo(RateMode.CAPPED_CRF);
        assertThat(out.bytes()).isLessThan(size(src));
        assertThat(out.vmafMean()).isGreaterThanOrEqualTo(cfg.targetFor(plan.top().rung()));
        assertThat(out.vmafP1()).isGreaterThanOrEqualTo(cfg.worst1For(plan.top().rung()));
        assertThat(out.crf()).isBetween(16, 23);
        assertThat(out.qualityFallback()).isFalse();
        assertThat(out.trail()).isNotEmpty();
        // the output really is what we asked for
        JsonNode o1 = probeOut(out.file());
        assertThat(stream(o1, "video").path("codec_name").asText()).isEqualTo("h264");
        assertThat(stream(o1, "video").path("pix_fmt").asText()).isEqualTo("yuv420p");
        assertThat(stream(o1, "video").path("profile").asText()).isEqualTo("High");
        assertThat(stream(o1, "video").path("width").asInt()).isEqualTo(640);
        System.out.printf("[video-test] inefficient 640x360: %d B → %d B (%.1f%% saved), crf %d, VMAF %.2f / p1 %.2f, %d ms%n",
                size(src), out.bytes(), 100.0 * (size(src) - out.bytes()) / size(src), out.crf(), out.vmafMean(), out.vmafP1(), out.encodeMs());
    }

    @Test @DisplayName("#8 an already-efficient source is remuxed: bytes preserved, no_gain, zero quality loss")
    void efficientSourceRemux() throws Exception {
        Path src = corpus.efficient("eff.mp4", 640, 360, 30, 4);
        ProbeInfo p = engine.probe(src);
        Plan plan = plan(p, src);
        assertThat(plan.strategy()).isEqualTo(Strategy.REMUX);
        Outcome out = encoder.encode(ctx(src, p, plan, work("eff")), plan.top()).orElseThrow();
        assertThat(out.mode()).isEqualTo(RateMode.REMUX);
        assertThat(out.noGain()).isTrue();
        assertThat(out.qualityFallback()).isFalse();
        assertThat(out.vmafMean()).isNull();                       // nothing to measure: the stream is untouched
        assertThat(out.bytes()).isBetween((long) (size(src) * 0.9), (long) (size(src) * 1.1));
        // the video bitstream is the same one (same bit_rate, same frame count)
        JsonNode a = stream(probeOut(src), "video"), b = stream(probeOut(out.file()), "video");
        assertThat(b.path("bit_rate").asText()).isEqualTo(a.path("bit_rate").asText());
        assertThat(b.path("nb_frames").asText()).isEqualTo(a.path("nb_frames").asText());
    }

    @Test @DisplayName("#12 when the gate cannot be met the top rung falls back to the original-quality stream — nothing worse is shipped")
    void gateUnreachableFallsBackToRemux() throws Exception {
        VideoProperties strict = VideoProperties.defaults();
        strict.getWorker().setFfmpegBin(corpus.ffmpeg); strict.getWorker().setFfprobeBin(corpus.ffprobe);
        strict.getSizePolicy().setRemuxBelowBytes(0);
        strict.getQuality().setMaxIterations(3);
        strict.getQuality().getTargets().replaceAll((k, v) -> 100.0);            // an impossible bar
        strict.getQuality().getWorst1pct().replaceAll((k, v) -> 100.0);
        VideoEngine e2 = new VideoEngine(strict, new FfmpegRunner(new MediaProperties()), M);
        RungEncoder enc2 = new RungEncoder(strict, e2);
        Path src = corpus.inefficient("strict.mp4", 640, 360, 30, 3);
        ProbeInfo p = e2.probe(src);
        Plan plan = VideoPlanner.plan(p, "post", null, size(src), strict);
        Outcome out = enc2.encode(ctx(src, p, plan, work("strict")), plan.top()).orElseThrow();
        assertThat(out.qualityFallback()).isTrue();
        assertThat(out.mode()).isEqualTo(RateMode.REMUX);
        assertThat(out.bytes()).isBetween((long) (size(src) * 0.9), (long) (size(src) * 1.1));
        assertThat(out.trail()).isNotEmpty();
    }

    @Test @DisplayName("a LOWER rung that cannot meet the gate is simply not produced")
    void lowerRungDropped() throws Exception {
        VideoProperties strict = VideoProperties.defaults();
        strict.getWorker().setFfmpegBin(corpus.ffmpeg); strict.getWorker().setFfprobeBin(corpus.ffprobe);
        strict.getSizePolicy().setRemuxBelowBytes(0);
        strict.getQuality().setMaxIterations(2);
        strict.getQuality().getTargets().replaceAll((k, v) -> 100.0);
        strict.getQuality().getWorst1pct().replaceAll((k, v) -> 100.0);
        VideoEngine e2 = new VideoEngine(strict, new FfmpegRunner(new MediaProperties()), M);
        RungEncoder enc2 = new RungEncoder(strict, e2);
        Path src = corpus.inefficient("strict2.mp4", 1280, 720, 30, 4);
        ProbeInfo p = e2.probe(src);
        Plan plan = VideoPlanner.plan(p, "post", null, size(src), strict);
        RungPlan lower = plan.rungs().stream().filter(r -> !r.top()).findFirst().orElseThrow();
        assertThat(enc2.encode(ctx(src, p, plan, work("strict2")), lower)).isEmpty();
    }

    @Test @DisplayName("the no-gain rule: an encode not clearly smaller than the remux is dropped for the remux (no_gain)")
    void noGainRule() throws Exception {
        VideoProperties p2 = VideoProperties.defaults();
        p2.getWorker().setFfmpegBin(corpus.ffmpeg); p2.getWorker().setFfprobeBin(corpus.ffprobe);
        p2.getSizePolicy().setRemuxBelowBytes(0);
        p2.getSizePolicy().setNoGainThreshold(0.999);             // demand 99.9 % savings: nothing qualifies
        VideoEngine e2 = new VideoEngine(p2, new FfmpegRunner(new MediaProperties()), M);
        RungEncoder enc2 = new RungEncoder(p2, e2);
        Path src = corpus.inefficient("nogain.mp4", 640, 360, 30, 3);
        ProbeInfo p = e2.probe(src);
        Plan plan = VideoPlanner.plan(p, "post", null, size(src), p2);
        assertThat(plan.strategy()).isEqualTo(Strategy.QUALITY_REENCODE);
        Outcome out = enc2.encode(ctx(src, p, plan, work("nogain")), plan.top()).orElseThrow();
        assertThat(out.mode()).isEqualTo(RateMode.REMUX);
        assertThat(out.noGain()).isTrue();
        assertThat(out.qualityFallback()).isFalse();
    }

    // ═════════════════════════════════════════════════════════════════════════
    //  media correctness (#9, #11, #13, #15, #22)
    // ═════════════════════════════════════════════════════════════════════════

    @Test @DisplayName("#15 rotation metadata: output is upright, even dimensions, no rotation tag left")
    void rotationAppliedToPixels() throws Exception {
        Path base = corpus.inefficient("rot-base.mp4", 640, 360, 30, 3);
        Path src = corpus.rotated("rot.mp4", base, 90);
        ProbeInfo p = engine.probe(src);
        assertThat(p.rotation()).isIn(90, 270);
        assertThat(p.orientedHeight()).isGreaterThan(p.orientedWidth());
        Plan plan = plan(p, src);
        assertThat(plan.applyRotation()).isTrue();
        Outcome out = encoder.encode(ctx(src, p, plan, work("rot")), plan.top()).orElseThrow();
        JsonNode v = stream(probeOut(out.file()), "video");
        assertThat(v.path("height").asInt()).isGreaterThan(v.path("width").asInt());
        assertThat(v.path("width").asInt() % 2).isZero();
        assertThat(v.path("height").asInt() % 2).isZero();
        assertThat(v.path("side_data_list").toString()).doesNotContain("rotation");
        assertThat(out.vmafMean()).isGreaterThanOrEqualTo(cfg.targetFor(plan.top().rung()));
    }

    @Test @DisplayName("#13 an HLG HDR clip comes out as 8-bit SDR BT.709")
    void hdrToSdr() throws Exception {
        Assumptions.assumeTrue(engine.caps().zscale() || true);
        Path src = corpus.hlg("hlg.mp4", 640, 360, 3);
        ProbeInfo p = engine.probe(src);
        assertThat(p.hdr()).isTrue();
        Plan plan = plan(p, src);
        assertThat(plan.toneMapHdr()).isTrue();
        Outcome out = encoder.encode(ctx(src, p, plan, work("hlg")), plan.top()).orElseThrow();
        JsonNode v = stream(probeOut(out.file()), "video");
        assertThat(v.path("pix_fmt").asText()).isEqualTo("yuv420p");
        assertThat(v.path("color_transfer").asText()).isEqualTo("bt709");
        assertThat(v.path("color_primaries").asText()).isEqualTo("bt709");
        assertThat(v.path("color_space").asText()).isEqualTo("bt709");
    }

    @Test @DisplayName("#13 a PQ (HDR10) clip is tone-mapped to 8-bit SDR BT.709 too (via the LUT chain), not refused")
    void pqHdrToSdr() throws Exception {
        Assumptions.assumeTrue(engine.caps().zscale() || engine.caps().lut3d(), "needs zscale or lut3d");
        Path src = corpus.pq("pq.mp4", 640, 360, 3);
        ProbeInfo p = engine.probe(src);
        assertThat(p.hdr()).isTrue();
        assertThat(FfmpegArgs.canToneMap(p, engine.caps())).isTrue();
        Plan plan = plan(p, src);
        assertThat(plan.toneMapHdr()).isTrue();
        Outcome out = encoder.encode(ctx(src, p, plan, work("pq")), plan.top()).orElseThrow();
        JsonNode v = stream(probeOut(out.file()), "video");
        assertThat(v.path("pix_fmt").asText()).isEqualTo("yuv420p");
        assertThat(v.path("color_transfer").asText()).isEqualTo("bt709");
        assertThat(v.path("color_primaries").asText()).isEqualTo("bt709");
        assertThat(out.vmafMean()).isGreaterThanOrEqualTo(cfg.targetFor(plan.top().rung()));
    }

    @Test @DisplayName("a variable-frame-rate source becomes constant frame rate at the nominal rate")
    void vfrToCfr() throws Exception {
        Path src = corpus.vfr("vfr.mp4", 640, 360, 4);
        ProbeInfo p = engine.probe(src);
        assertThat(p.vfr()).isTrue();
        Plan plan = plan(p, src);
        assertThat(plan.constantFps()).isTrue();
        Outcome out = encoder.encode(ctx(src, p, plan, work("vfr")), plan.top()).orElseThrow();
        JsonNode v = stream(probeOut(out.file()), "video");
        double r = FfprobeParser.rate(v.path("r_frame_rate").asText()), avg = FfprobeParser.rate(v.path("avg_frame_rate").asText());
        assertThat(r).isEqualTo(p.fps());                         // the nominal rate is kept
        assertThat(Math.abs(avg - r) / r).isLessThan(0.02);        // and the output is genuinely constant
    }

    @Test @DisplayName("#9 a 60 fps source keeps 60 fps on the top rung")
    void sixtyFps() throws Exception {
        Path src = corpus.inefficient("fps60.mp4", 640, 360, 60, 3);
        ProbeInfo p = engine.probe(src);
        assertThat(p.fps()).isEqualTo(60.0);
        Plan plan = plan(p, src);
        assertThat(plan.top().fps()).isEqualTo(60.0);
        Outcome out = encoder.encode(ctx(src, p, plan, work("fps60")), plan.top()).orElseThrow();
        assertThat(FfprobeParser.rate(stream(probeOut(out.file()), "video").path("r_frame_rate").asText())).isEqualTo(60.0);
        assertThat(out.vmafMean()).isGreaterThanOrEqualTo(cfg.targetFor(plan.top().rung()));
    }

    @Test @DisplayName("#11 AAC ≥ 128 kbps is copied bit-for-bit; non-AAC and mono are re-encoded as AAC; silent stays silent")
    void audioHandling() throws Exception {
        Path src = corpus.inefficient("aud.mp4", 640, 360, 30, 3);
        ProbeInfo p = engine.probe(src);
        Plan plan = plan(p, src);
        assertThat(plan.top().audioCopy()).isTrue();
        Outcome out = encoder.encode(ctx(src, p, plan, work("aud")), plan.top()).orElseThrow();
        assertThat(stream(probeOut(out.file()), "audio").path("codec_name").asText()).isEqualTo("aac");
        assertThat(audioMd5(out.file())).as("the AAC stream must be copied bit-for-bit").isEqualTo(audioMd5(src));
        assertThat(out.audioCopied()).isTrue();

        Path mono = corpus.monoMp3("mono.mp4", 640, 360, 3);
        ProbeInfo pm = engine.probe(mono);
        Plan plm = plan(pm, mono);
        assertThat(plm.top().audioCopy()).isFalse();
        Outcome om = encoder.encode(ctx(mono, pm, plm, work("mono")), plm.top()).orElseThrow();
        JsonNode am = stream(probeOut(om.file()), "audio");
        assertThat(am.path("codec_name").asText()).isEqualTo("aac");
        assertThat(am.path("channels").asInt()).isEqualTo(1);

        Path silent = corpus.silent("silent.mp4", 640, 360, 3);
        ProbeInfo ps = engine.probe(silent);
        Plan pls = plan(ps, silent);
        Outcome os = encoder.encode(ctx(silent, ps, pls, work("silent")), pls.top()).orElseThrow();
        assertThat(stream(probeOut(os.file()), "audio")).isNull();
    }

    @Test @DisplayName("#22 no private metadata survives: GPS, device, title, comment, handler names, encoder tag")
    void metadataStrippedForReal() throws Exception {
        Path src = corpus.withPrivateMetadata("private.mp4", 640, 360, 3);
        String srcJson = corpus.probeJson(src);
        assertThat(srcJson).contains("Private title").contains("+35.6895+139.6917/");    // the source really carries them
        ProbeInfo p = engine.probe(src);
        for (boolean remux : new boolean[]{false, true}) {
            Plan plan = plan(p, src);
            RungPlan top = plan.top();
            Outcome out;
            if (remux) {
                RungPlan copy = new RungPlan(top.rung(), top.width(), top.height(), top.fps(), true, RateMode.REMUX, "h264", 20, 16, 23,
                        top.startKbps(), top.ceilingKbps(), top.preset(), Lane.FAST, true, top.audioKbps(), false);
                out = encoder.encode(ctx(src, p, plan, work("meta-remux")), copy).orElseThrow();
            } else {
                out = encoder.encode(ctx(src, p, plan, work("meta-enc")), top).orElseThrow();
            }
            String json = corpus.probeJson(out.file());
            assertThat(json).as("remux=" + remux).doesNotContain("Private title").doesNotContain("secret note").doesNotContain("iPhone")
                    .doesNotContain("35.6895").doesNotContain("Camera");
            JsonNode root = M.readTree(json);
            List<String> keys = new ArrayList<>();
            root.path("format").path("tags").fieldNames().forEachRemaining(keys::add);
            for (JsonNode s : root.path("streams")) s.path("tags").fieldNames().forEachRemaining(keys::add);
            assertThat(keys).as("remux=" + remux + " tags: " + keys)
                    .isSubsetOf("major_brand", "minor_version", "compatible_brands", "handler_name", "language", "vendor_id");
            assertThat(root.path("chapters")).isEmpty();
            assertThat(root.path("streams")).hasSize(2);               // only the first video and first audio were mapped
        }
    }

    @Test @DisplayName("keyframes are on a 2-second grid in every rung, so HLS rungs align; the ladder keeps aspect")
    void keyframeAlignmentAndHls() throws Exception {
        Path src = corpus.inefficient("ladder.mp4", 1280, 720, 30, 8);
        ProbeInfo p = engine.probe(src);
        Plan plan = plan(p, src);
        assertThat(plan.rungs().stream().map(RungPlan::rung)).contains(720, 480, 360, 240);
        Path w = work("ladder");
        List<Path> files = new ArrayList<>();
        for (RungPlan r : plan.rungs()) {
            if (r.rung() != 480 && r.rung() != 240) continue;                        // two rungs are enough to prove alignment
            Outcome out = encoder.encode(ctx(src, p, plan, w), r).orElseThrow();
            files.add(out.file());
            assertThat(engine.maxKeyframeGap(out.file(), p.durationS())).isLessThanOrEqualTo(2.6);
        }
        List<Double> k0 = keyframeTimes(files.get(0)), k1 = keyframeTimes(files.get(1));
        assertThat(k0).hasSameSizeAs(k1);
        for (int i = 0; i < k0.size(); i++) assertThat(k0.get(i)).isCloseTo(k1.get(i), org.assertj.core.data.Offset.offset(0.05));

        // HLS CMAF: 2 s segments, init + .m4s, relative names only
        Path hls = Files.createDirectories(w.resolve("hls"));
        ProcessRunner.Result r = ProcessRunner.run(FfmpegArgs.hlsFmp4(corpus.ffmpeg, files.get(0), 2), hls, 120, null);
        assertThat(r.ok()).as(r.output()).isTrue();
        String playlist = Files.readString(hls.resolve("playlist.m3u8"));
        assertThat(playlist).contains("#EXT-X-MAP:URI=\"init.mp4\"").contains("segment_0.m4s").contains("#EXTINF:2.0").contains("#EXT-X-ENDLIST");
        assertThat(playlist).doesNotContain(tmp.toString()).doesNotContain("/private");
        assertThat(Files.exists(hls.resolve("init.mp4"))).isTrue();
    }

    private String audioMd5(Path f) {
        ProcessRunner.Result r = ProcessRunner.run(List.of(corpus.ffmpeg, "-hide_banner", "-loglevel", "error", "-i", f.toString(), "-map", "0:a:0", "-c", "copy", "-f", "md5", "-"), null, 60, null);
        return r.output().trim();
    }

    private List<Double> keyframeTimes(Path f) throws Exception {
        ProcessRunner.Result r = ProcessRunner.run(FfmpegArgs.keyframes(corpus.ffprobe, f), null, 60, null);
        List<Double> t = new ArrayList<>();
        for (String line : r.output().split("\\R")) {
            for (String tok : line.split(",")) { try { t.add(Double.parseDouble(tok.trim())); break; } catch (NumberFormatException ignored) { /* next */ } }
        }
        return t;
    }

    // ═════════════════════════════════════════════════════════════════════════
    //  bounded resources, cancellation (#19)
    // ═════════════════════════════════════════════════════════════════════════

    @Test @DisplayName("#19 a cancelled encode stops at once with Cancelled and leaves no ffmpeg process behind")
    void cancellation() throws Exception {
        Path src = corpus.inefficient("cancel.mp4", 640, 360, 30, 6);
        ProbeInfo p = engine.probe(src);
        Plan plan = plan(p, src);
        Ctx c = new Ctx(src, p, plan, work("cancel"), 240, () -> true, size(src));
        long t0 = System.currentTimeMillis();
        assertThrows(VideoFailure.Cancelled.class, () -> encoder.encode(c, plan.top()));
        assertThat(System.currentTimeMillis() - t0).isLessThan(15_000);
        Thread.sleep(300);
        assertThat(ProcessHandle.current().descendants().filter(h -> h.info().command().orElse("").contains("ffmpeg")).count()).isZero();
    }

    @Test @DisplayName("a runaway command is killed at the timeout, children included")
    void timeoutKillsProcessTree() {
        long t0 = System.currentTimeMillis();
        ProcessRunner.Result r = ProcessRunner.run(List.of("sh", "-c", "sleep 31 & sleep 32 & wait"), null, 1, null);
        assertThat(r.timedOut()).isTrue();
        assertThat(System.currentTimeMillis() - t0).isLessThan(8000);
        assertThat(ProcessHandle.current().descendants().filter(h -> h.info().commandLine().orElse("").contains("sleep 3")).count()).isZero();
    }
}
