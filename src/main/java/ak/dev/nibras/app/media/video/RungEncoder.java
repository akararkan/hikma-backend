package ak.dev.nibras.app.media.video;

import ak.dev.nibras.app.media.video.QualitySearch.Measure;
import ak.dev.nibras.app.media.video.VideoModel.Plan;
import ak.dev.nibras.app.media.video.VideoModel.RateMode;
import ak.dev.nibras.app.media.video.VideoModel.RungPlan;
import ak.dev.nibras.app.media.video.VideoModel.Strategy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.BooleanSupplier;

/**
 * Produces ONE rendition under the quality gate (spec §5). The rules it enforces, in this order:
 * <ol>
 *   <li>a REMUX rung is a stream copy — zero quality loss, nothing to measure;</li>
 *   <li>a CRF rung searches (≤ {@code max-iterations}) for the HIGHEST CRF whose VMAF mean AND worst-1 % meet the targets,
 *       measured on sample chunks (the whole file when it is short);</li>
 *   <li>the chosen CRF is encoded in full and the FINAL FILE is verified; a miss lowers the CRF toward the floor and raises
 *       the bitrate ceiling, twice at most;</li>
 *   <li>nothing passes even at the floor → the top rung falls back to the original-quality stream (remux, flagged
 *       {@code quality_fallback}); a compatibility transcode ships at the floor with the cap lifted (bounded by the size
 *       factor); a LOWER rung is simply not produced. <b>An encode that fails the gate is never shipped.</b></li>
 *   <li>the no-gain rule: an encode less than 10 % smaller than the remux of the same quality is dropped for the remux.</li>
 * </ol>
 */
@Slf4j
@Component
public class RungEncoder {

    private final VideoProperties props;
    private final VideoEngine engine;

    public RungEncoder(VideoProperties props, VideoEngine engine) { this.props = props; this.engine = engine; }

    /** Everything a rung encode needs from the job. */
    public record Ctx(Path src, ProbeInfo probe, Plan plan, Path work, int timeoutSeconds, BooleanSupplier cancelled, long sourceBytes) { }

    public record Outcome(RungPlan rung, Path file, long bytes, String codec, RateMode mode, Integer crf, String preset,
                          Double vmafMean, Double vmafP1, boolean noGain, boolean qualityFallback, boolean audioCopied,
                          long videoKbps, long encodeMs, String note, List<String> trail, boolean sizeFactorExceeded) {
        public Outcome(RungPlan rung, Path file, long bytes, String codec, RateMode mode, Integer crf, String preset,
                       Double vmafMean, Double vmafP1, boolean noGain, boolean qualityFallback, boolean audioCopied,
                       long videoKbps, long encodeMs, String note, List<String> trail) {
            this(rung, file, bytes, codec, mode, crf, preset, vmafMean, vmafP1, noGain, qualityFallback, audioCopied, videoKbps,
                    encodeMs, note, trail, false);
        }

        Outcome flagged(boolean exceeded) {
            return new Outcome(rung, file, bytes, codec, mode, crf, preset, vmafMean, vmafP1, noGain, qualityFallback, audioCopied,
                    videoKbps, encodeMs, note, trail, exceeded);
        }
    }

    // ═════════════════════════════════════════════════════════════════════════

    public Optional<Outcome> encode(Ctx c, RungPlan r) {
        long t0 = System.currentTimeMillis();
        if (r.mode() == RateMode.REMUX) return Optional.of(remux(c, r, false, t0, "stream copy"));
        if (r.mode() == RateMode.TWO_PASS) return Optional.of(twoPass(c, r, t0));
        return crf(c, r, "h264", t0);
    }

    /** AV1 for a popular video (spec §6): the same targets; kept only if it also beats the H.264 rendition by the no-gain margin. */
    public Optional<Outcome> encodeAv1(Ctx c, RungPlan r, long h264Bytes) {
        long t0 = System.currentTimeMillis();
        if (!engine.caps().libsvtav1()) return Optional.empty();
        Optional<Outcome> o = crf(c, r, "av1", t0);
        if (o.isPresent() && h264Bytes > 0
                && o.get().bytes() > h264Bytes * (1.0 - props.getSizePolicy().getNoGainThreshold())) {
            log.info("[VIDEO] AV1 rung {} is not {}% smaller than H.264 ({} vs {} bytes) — dropped", r.rung(),
                    (int) (props.getSizePolicy().getNoGainThreshold() * 100), o.get().bytes(), h264Bytes);
            return Optional.empty();
        }
        return o;
    }

    // ── remux ────────────────────────────────────────────────────────────────

    private Outcome remux(Ctx c, RungPlan r, boolean fallback, long t0, String note) {
        Path out = c.work().resolve("r" + r.rung() + "_remux.mp4");
        ProcessRunner.Result res = engine.exec(FfmpegArgs.remux(engine.ffmpeg(), c.src(), out, c.probe(), r), c.work(), c.timeoutSeconds(), c.cancelled());
        if (!res.ok() || !exists(out)) throw VideoFailure.transientFailure("REMUX_FAILED", "remux failed: " + VideoEngine.tail(res.output()));
        long bytes = size(out);
        return new Outcome(r, out, bytes, "copy", RateMode.REMUX, null, null, null, null,
                !fallback, fallback, r.audioCopy(), c.probe().effectiveVideoBitrate() / 1000,
                System.currentTimeMillis() - t0, note, List.of());
    }

    // ── capped CRF with the quality gate ─────────────────────────────────────

    private Optional<Outcome> crf(Ctx c, RungPlan r, String codec, long t0) {
        boolean av1 = codec.equals("av1");
        VideoProperties.Quality q = props.getQuality();
        int crfStart = av1 ? q.getAv1().getCrf() : r.crfStart();
        int crfMin = av1 ? q.getAv1().getMinCrf() : r.crfMin();
        int crfMax = av1 ? q.getAv1().getMaxCrf() : r.crfMax();
        double target = props.targetFor(r.rung()), worst1 = props.worst1For(r.rung());
        List<String> trail = new ArrayList<>();

        List<SamplePicker.Sample> samples = pickSamples(c);
        boolean whole = samples.size() == 1 && samples.get(0).start() <= 0.001 && samples.get(0).length() >= c.probe().durationS() - 0.05;
        double sampleTotal = samples.stream().mapToDouble(SamplePicker.Sample::length).sum();

        QualitySearch.Result search = QualitySearch.search(crfStart, crfMin, crfMax, q.getMaxIterations(), target, worst1, crfCandidate -> {
            Measure m = measureSamples(c, r, codec, crfCandidate, crfStart, samples, whole, sampleTotal);
            trail.add(String.format(java.util.Locale.ROOT, "crf %d → vmaf %.2f / p1 %.2f / ~%d B", crfCandidate, m.mean(), m.p1(), m.bytes()));
            return m;
        });

        Outcome best = null;
        if (search.passed()) {
            int crf = search.bestCrf();
            double factor = ceilingFactor(crf, crfStart);
            for (int attempt = 0; attempt < 3 && best == null; attempt++) {
                Outcome full = encodeFull(c, r, codec, crf, factor, target, worst1, t0, trail);
                if (full.vmafMean() != null && full.vmafMean() >= target && full.vmafP1() >= worst1) { best = full; break; }
                if (crf <= crfMin) break;
                crf = Math.max(crfMin, crf - 2);                       // lower toward the floor …
                factor = Math.max(factor, ceilingFactor(crf, crfStart)) * 1.15;   // … and raise the ceiling (§5.3 step 5)
                trail.add("final verify missed the gate → retry at crf " + crf);
            }
        }
        if (best == null) {
            // Not even the floor passes (or the search never found a passing point).
            if (av1) return Optional.empty();                          // AV1 is optional: simply not produced
            if (r.top() && c.plan().strategy() != Strategy.COMPAT_TRANSCODE) {
                log.warn("[VIDEO] top rung {} cannot meet the quality gate → original-quality stream (quality_fallback)", r.rung());
                RungPlan copy = remuxPlan(r, c);
                return Optional.of(withTrail(remux(c, copy, true, t0, "quality gate unreachable: kept the original-quality stream"), trail));
            }
            if (r.top()) {
                // compatibility transcode: floor CRF with the cap lifted, bounded by the size factor — flagged, never silent
                double factor = 2.0;
                Outcome forced = encodeFull(c, r, codec, crfMin, factor, target, worst1, t0, trail);
                trail.add("compat transcode shipped at the CRF floor with the bitrate cap lifted");
                return Optional.of(new Outcome(forced.rung(), forced.file(), forced.bytes(), forced.codec(), forced.mode(), forced.crf(),
                        forced.preset(), forced.vmafMean(), forced.vmafP1(), false, true, forced.audioCopied(), forced.videoKbps(),
                        forced.encodeMs(), "quality gate unreachable even at the floor", trail,
                        exceedsFactor(c, forced.bytes())));
            }
            log.warn("[VIDEO] lower rung {} cannot meet the quality gate — not produced", r.rung());
            return Optional.empty();
        }

        // ── no-gain rule (top rung of a source that could simply have been remuxed) ──
        boolean remuxable = r.top() && !av1 && c.plan().strategy() == Strategy.QUALITY_REENCODE;
        if (remuxable && best.bytes() > c.sourceBytes() * (1.0 - props.getSizePolicy().getNoGainThreshold())) {
            log.info("[VIDEO] rung {}: {} B vs source {} B — under the {}% gain threshold, keeping the remux", r.rung(), best.bytes(),
                    c.sourceBytes(), (int) (props.getSizePolicy().getNoGainThreshold() * 100));
            RungPlan copy = remuxPlan(r, c);
            return Optional.of(withTrail(remux(c, copy, false, t0, "no gain: re-encode was not ≥ " + (int) (props.getSizePolicy().getNoGainThreshold() * 100) + "% smaller"), trail));
        }
        if (r.top() && !av1 && exceedsFactor(c, best.bytes())) {
            // Quality wins (spec §4.2): the gate passed, but H.264 needed more than factor × the source. Shipped, never silent.
            trail.add(String.format(java.util.Locale.ROOT, "size factor exceeded: %d B vs source %d B (limit %.2f×) — quality gate passed, kept",
                    best.bytes(), c.sourceBytes(), props.getSizePolicy().getCompatibilityTranscodeMaxSizeFactor()));
            best = best.flagged(true);
        }
        return Optional.of(best);
    }

    /** A compatibility transcode of the top rung that came out larger than {@code factor × source}. */
    private boolean exceedsFactor(Ctx c, long bytes) {
        return c.plan().strategy() == Strategy.COMPAT_TRANSCODE && c.sourceBytes() > 0
                && bytes > c.sourceBytes() * props.getSizePolicy().getCompatibilityTranscodeMaxSizeFactor();
    }

    private Outcome encodeFull(Ctx c, RungPlan r, String codec, int crf, double factor, double target, double worst1, long t0, List<String> trail) {
        boolean av1 = codec.equals("av1");
        Path out = c.work().resolve("r" + r.rung() + "_" + codec + "_crf" + crf + ".mp4");
        List<String> cmd = av1
                ? FfmpegArgs.encodeAv1(engine.ffmpeg(), c.src(), out, c.probe(), c.plan(), r, engine.caps(), crf, props.getQuality().getAv1().getPreset(), true)
                : FfmpegArgs.encodeH264(engine.ffmpeg(), c.src(), out, c.probe(), c.plan(), r, engine.caps(), crf, factor, r.preset(), null, null, true);
        ProcessRunner.Result res = engine.exec(cmd, c.work(), c.timeoutSeconds(), c.cancelled());
        if (!res.ok() || !exists(out)) throw VideoFailure.transientFailure("ENCODE_FAILED", "encode failed: " + VideoEngine.tail(res.output()));

        // verify the FINAL file (dense subset for long videos, spec §5.3 step 4)
        int subsample = c.probe().durationS() > props.getQuality().getFullVerifyMaxSeconds()
                ? (int) Math.min(10, Math.ceil(c.probe().durationS() / props.getQuality().getFullVerifyMaxSeconds())) : 1;
        double[] frames = engine.vmafFrames(out, c.src(), c.probe(), c.plan(), r, null, null, subsample, c.work(),
                "final_" + r.rung() + "_" + codec + "_" + crf + ".json", c.timeoutSeconds(), c.cancelled());
        VmafLog.Score s = VmafLog.of(frames);
        trail.add(String.format(java.util.Locale.ROOT, "final crf %d → vmaf %.2f / p1 %.2f / %d B (%d frames scored)", crf, s.mean(), s.p1(), size(out), s.frames()));
        long bytes = size(out);
        long kbps = c.probe().durationS() > 0 ? (long) (bytes * 8 / c.probe().durationS() / 1000) : 0;
        return new Outcome(r, out, bytes, codec, RateMode.CAPPED_CRF, crf, av1 ? String.valueOf(props.getQuality().getAv1().getPreset()) : r.preset(),
                s.mean(), s.p1(), false, false, r.audioCopy() && !av1 ? r.audioCopy() : false, kbps, System.currentTimeMillis() - t0, null, trail);
    }

    private Measure measureSamples(Ctx c, RungPlan r, String codec, int crf, int crfStart, List<SamplePicker.Sample> samples,
                                   boolean whole, double sampleTotal) {
        boolean av1 = codec.equals("av1");
        List<double[]> perChunk = new ArrayList<>();
        long bytes = 0;
        int i = 0;
        for (SamplePicker.Sample s : samples) {
            Double ss = whole ? null : s.start(), t = whole ? null : s.length();
            Path out = c.work().resolve("s" + r.rung() + "_" + codec + "_" + (i++) + "_crf" + crf + ".mp4");
            List<String> cmd = av1
                    ? sampleAv1(c, r, out, crf, ss, t)
                    : FfmpegArgs.encodeH264(engine.ffmpeg(), c.src(), out, c.probe(), c.plan(), r, engine.caps(), crf,
                            ceilingFactor(crf, crfStart), whole ? r.preset() : r.preset(), ss, t, false);
            ProcessRunner.Result res = engine.exec(cmd, c.work(), c.timeoutSeconds(), c.cancelled());
            if (!res.ok() || !exists(out)) throw VideoFailure.transientFailure("SAMPLE_ENCODE_FAILED", "sample encode failed: " + VideoEngine.tail(res.output()));
            bytes += size(out);
            perChunk.add(engine.vmafFrames(out, c.src(), c.probe(), c.plan(), r, ss, t, 1, c.work(),
                    "smp_" + r.rung() + "_" + codec + "_" + i + "_" + crf + ".json", c.timeoutSeconds(), c.cancelled()));
            try { Files.deleteIfExists(out); } catch (Exception ignored) { /* temp dir removed at the end */ }
        }
        VmafLog.Score s = VmafLog.pool(perChunk);
        long projected = sampleTotal > 0 ? (long) (bytes * (c.probe().durationS() / sampleTotal)) : bytes;
        return new Measure(s.mean(), s.p1(), projected);
    }

    private List<String> sampleAv1(Ctx c, RungPlan r, Path out, int crf, Double ss, Double t) {
        // the AV1 sample goes through the same builder with the time window applied as input options
        List<String> full = FfmpegArgs.encodeAv1(engine.ffmpeg(), c.src(), out, c.probe(), c.plan(), r, engine.caps(), crf,
                props.getQuality().getAv1().getPreset(), false);
        if (ss == null) return full;
        List<String> cmd = new ArrayList<>(full);
        int at = cmd.indexOf("-i");
        cmd.add(at, "-t"); cmd.add(at + 1, FfmpegArgs.fmt(t));
        cmd.add(at, "-ss"); cmd.add(at + 1, FfmpegArgs.fmt(ss));
        return cmd;
    }

    // ── two-pass VBV (target-size mode) ──────────────────────────────────────

    private Outcome twoPass(Ctx c, RungPlan r, long t0) {
        Path prefix = c.work().resolve("pass_" + r.rung());
        ProcessRunner.Result p1 = engine.exec(FfmpegArgs.twoPassFirst(engine.ffmpeg(), c.src(), c.probe(), c.plan(), r, engine.caps(), prefix), c.work(), c.timeoutSeconds(), c.cancelled());
        if (!p1.ok()) throw VideoFailure.transientFailure("TWOPASS_FAILED", "first pass failed: " + VideoEngine.tail(p1.output()));
        long limit = c.plan().predictedBytes();
        double factor = 1.0;
        Path out = c.work().resolve("r" + r.rung() + "_twopass.mp4");
        long bytes = 0;
        for (int attempt = 0; attempt < 3; attempt++) {                 // first try + at most 2 correction passes (§7)
            ProcessRunner.Result p2 = engine.exec(FfmpegArgs.twoPassSecond(engine.ffmpeg(), c.src(), out, c.probe(), c.plan(), r, engine.caps(), prefix, factor), c.work(), c.timeoutSeconds(), c.cancelled());
            if (!p2.ok() || !exists(out)) throw VideoFailure.transientFailure("TWOPASS_FAILED", "second pass failed: " + VideoEngine.tail(p2.output()));
            bytes = size(out);
            if (bytes <= limit || limit <= 0) break;
            factor *= (double) limit / bytes * 0.97;
        }
        if (limit > 0 && bytes > limit)
            throw VideoFailure.permanent("TARGET_UNREACHABLE", "could not reach the target size at the quality floor");
        return new Outcome(r, out, bytes, "h264", RateMode.TWO_PASS, null, r.preset(), null, null, false, false, false,
                r.startKbps(), System.currentTimeMillis() - t0, "target-size two-pass", List.of());
    }

    // ── helpers ──────────────────────────────────────────────────────────────

    /** Lower CRF than the start gets more headroom (spec §5.3 step 5). */
    static double ceilingFactor(int crf, int crfStart) { return crf < crfStart ? 1.0 + 0.25 * (crfStart - crf) : 1.0; }

    private List<SamplePicker.Sample> pickSamples(Ctx c) {
        VideoProperties.Quality q = props.getQuality();
        double dur = c.probe().durationS();
        if (dur <= q.getSampleChunkSeconds() * 2.0 || q.getSampleChunks() <= 1) return List.of(new SamplePicker.Sample(0, dur));
        double[][] scan = engine.scan(c.src(), Math.max(60, c.timeoutSeconds() / 2), c.cancelled());
        return SamplePicker.pick(dur, q.getSampleChunks(), q.getSampleChunkSeconds(), scan[0], scan[1], scan[2]);
    }

    private static RungPlan remuxPlan(RungPlan r, Ctx c) {
        boolean copyAudio = c.probe().hasAudio() && c.probe().acodec().equalsIgnoreCase("aac");
        return new RungPlan(r.rung(), r.width(), r.height(), r.fps(), r.top(), RateMode.REMUX, "h264", r.crfStart(), r.crfMin(), r.crfMax(),
                r.startKbps(), r.ceilingKbps(), r.preset(), r.lane(), copyAudio || r.audioCopy(), r.audioKbps(), r.mono());
    }

    private static Outcome withTrail(Outcome o, List<String> trail) {
        return new Outcome(o.rung(), o.file(), o.bytes(), o.codec(), o.mode(), o.crf(), o.preset(), o.vmafMean(), o.vmafP1(), o.noGain(),
                o.qualityFallback(), o.audioCopied(), o.videoKbps(), o.encodeMs(), o.note(), trail);
    }

    private static boolean exists(Path p) { try { return Files.exists(p) && Files.size(p) > 0; } catch (Exception e) { return false; } }
    private static long size(Path p) { try { return Files.size(p); } catch (Exception e) { return 0; } }
}
