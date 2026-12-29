package ak.dev.nibras.app.media.video;

import ak.dev.nibras.app.media.service.FfmpegRunner;
import ak.dev.nibras.app.media.video.VideoModel.Plan;
import ak.dev.nibras.app.media.video.VideoModel.RungPlan;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.function.BooleanSupplier;

/**
 * The thin layer between the pipeline and the ffmpeg / ffprobe binaries: capability detection, probing + validation by
 * content (never by extension or the client's Content-Type, spec §13), the keyframe scan, the sample-complexity scan and
 * the VMAF run. Everything it runs goes through {@link ProcessRunner} (argument arrays, timeouts, tree-kill, cancel).
 */
@Slf4j
@Component
public class VideoEngine {

    private final VideoProperties props;
    private final FfmpegRunner legacy;
    private final ObjectMapper mapper;
    private volatile FfmpegArgs.Caps caps;

    public VideoEngine(VideoProperties props, FfmpegRunner legacy, ObjectMapper mapper) {
        this.props = props; this.legacy = legacy; this.mapper = mapper;
    }

    public String ffmpeg() {
        String b = props.getWorker().getFfmpegBin();
        return b == null || b.isBlank() ? legacy.ffmpegBin() : b;
    }

    public String ffprobe() {
        String b = props.getWorker().getFfprobeBin();
        return b == null || b.isBlank() ? legacy.ffprobeBin() : b;
    }

    /** What this ffmpeg build can do. Cached; logged once so an under-provisioned worker is obvious. */
    public FfmpegArgs.Caps caps() {
        FfmpegArgs.Caps c = caps;
        if (c != null) {
            if (c.lut3d() && c.hdrLutDir() != null && !java.nio.file.Files.isRegularFile(java.nio.file.Path.of(c.hdrLutDir()).resolve("pq-v1-" + HdrLut.SIZE + ".cube"))) {
                String dir = hdrLutDirectory();            // something (an OS temp cleaner) removed them: write them again
                c = new FfmpegArgs.Caps(c.libx264(), c.libsvtav1(), c.libvmaf(), c.zscale(), c.tonemap(), c.aac(), c.major(), c.lut3d(), dir);
                caps = c;
            }
            return c;
        }
        String filters = out(List.of(ffmpeg(), "-hide_banner", "-filters"));
        String encoders = out(List.of(ffmpeg(), "-hide_banner", "-encoders"));
        String version = out(List.of(ffmpeg(), "-version"));
        int major = 0;
        try {
            String first = version.lines().findFirst().orElse("");
            String v = first.replaceAll(".*version\\s+n?(\\d+).*", "$1");
            major = Integer.parseInt(v.replaceAll("\\D.*", ""));
        } catch (Exception ignored) { /* git builds have no number */ }
        c = new FfmpegArgs.Caps(encoders.contains("libx264"), encoders.contains("libsvtav1"), filters.contains(" libvmaf "),
                filters.contains(" zscale "), filters.contains(" tonemap "), encoders.contains(" aac "), major,
                filters.contains(" lut3d "), filters.contains(" lut3d ") ? hdrLutDirectory() : null);
        log.info("[VIDEO] ffmpeg caps: {} (version major {})", c, major);
        if (major > 0 && major < props.getWorker().getMinFfmpegMajor())
            log.warn("[VIDEO] ffmpeg major {} is older than the pinned minimum {}", major, props.getWorker().getMinFfmpegMajor());
        caps = c;
        return c;
    }

    /**
     * Where the HDR tone-mapping LUTs live: NOT inside the per-job tmp dir (its orphan sweeper deletes old entries), but in a
     * sibling cache directory of the JVM's temp dir — the writable tmpfs in the container. Generated once, reused.
     */
    private String hdrLutDirectory() {
        try {
            String configured = props.getWorker().getHdrLutDir();
            java.nio.file.Path dir = configured == null || configured.isBlank()
                    ? java.nio.file.Path.of(System.getProperty("java.io.tmpdir")).resolve("nibras-hdr-luts") : java.nio.file.Path.of(configured);
            HdrLut.ensure(dir, HdrLut.Kind.PQ);
            HdrLut.ensure(dir, HdrLut.Kind.HLG);
            return dir.toAbsolutePath().toString();
        } catch (Exception e) {
            log.warn("[VIDEO] HDR tone-mapping LUTs could not be written ({}): HLG falls back to the colour-space approximation, PQ is refused", e.toString());
            return null;
        }
    }

    /** The worker cannot run without these; checked when the worker role starts. */
    public void requireCapabilities() {
        FfmpegArgs.Caps c = caps();
        if (!c.libx264() || !c.aac()) throw new IllegalStateException("ffmpeg needs libx264 and aac");
        if (!c.libvmaf()) throw new IllegalStateException("ffmpeg needs libvmaf: the quality gate cannot run without it");
    }

    private String out(List<String> cmd) {
        ProcessRunner.Result r = ProcessRunner.run(cmd, null, 20, null);
        return r.output() == null ? "" : r.output();
    }

    // ── probe + validate ─────────────────────────────────────────────────────

    public ProbeInfo probe(Path file) {
        long size;
        try { size = Files.size(file); } catch (Exception e) { throw VideoFailure.permanent("INVALID_VIDEO", "file not readable"); }
        if (size <= 0) throw new VideoRejectedException(VideoErrorCode.INVALID_VIDEO, null, null, "empty file");
        ProcessRunner.Result r = ProcessRunner.run(FfmpegArgs.probe(ffprobe(), file), null, 30, null);
        if (r.timedOut()) throw VideoFailure.transientFailure("PROBE_TIMEOUT", "ffprobe timed out");
        if (!r.ok()) {
            String o = r.output() == null ? "" : r.output();
            if (o.contains("not on whitelist") || o.contains("Operation not permitted"))
                throw new VideoRejectedException(VideoErrorCode.UNSUPPORTED_FORMAT, null, null, "container not allowed");
            throw new VideoRejectedException(VideoErrorCode.INVALID_VIDEO, null, null, null);
        }
        try {
            JsonNode root = mapper.readTree(r.output());
            return FfprobeParser.parse(root, size);
        } catch (Exception e) {
            throw new VideoRejectedException(VideoErrorCode.INVALID_VIDEO, null, null, null);
        }
    }

    /** Content validation of §13: a real video stream, sane dimensions / rate / duration / stream count, allowed container. */
    public void validate(ProbeInfo p, String useCase) {
        VideoProperties.Limits l = props.getLimits();
        if (!p.hasVideo() || p.attachedPicOnly()) throw new VideoRejectedException(VideoErrorCode.INVALID_VIDEO, null, null, "no video stream");
        if (!FfprobeParser.formatAccepted(p.formatName())) throw new VideoRejectedException(VideoErrorCode.UNSUPPORTED_FORMAT, null, null, p.formatName());
        if (p.width() <= 0 || p.height() <= 0 || p.width() > Math.max(l.getMaxWidth(), l.getMaxHeight()) || p.height() > Math.max(l.getMaxWidth(), l.getMaxHeight())
                || (long) p.width() * p.height() > (long) l.getMaxWidth() * l.getMaxHeight())
            throw new VideoRejectedException(VideoErrorCode.INVALID_VIDEO, null, null, "unsupported resolution");
        if (p.fps() <= 0 || p.fps() > l.getMaxFps()) throw new VideoRejectedException(VideoErrorCode.INVALID_VIDEO, null, null, "unsupported frame rate");
        if (p.durationS() <= 0) throw new VideoRejectedException(VideoErrorCode.INVALID_VIDEO, null, null, "unknown duration");
        if (p.totalStreams() > l.getMaxStreams()) throw new VideoRejectedException(VideoErrorCode.INVALID_VIDEO, null, null, "too many streams");
        if (p.nbFrames() > l.getMaxFrames() || p.durationS() * p.fps() > l.getMaxFrames() * 1.0)
            throw new VideoRejectedException(VideoErrorCode.INVALID_VIDEO, null, null, "too many frames");
        Integer max = props.maxDurationSFor(useCase);
        if (max != null && p.durationS() > max + 0.5) throw new VideoRejectedException(VideoErrorCode.DURATION_TOO_LONG, null, null, null);
    }

    /** Largest gap between consecutive keyframes (s); a very large value means irregular GOPs that cannot join an aligned HLS ladder. */
    public double maxKeyframeGap(Path file, double duration) {
        ProcessRunner.Result r = ProcessRunner.run(FfmpegArgs.keyframes(ffprobe(), file), null, 60, null);
        if (!r.ok()) return Double.MAX_VALUE;
        List<Double> t = new ArrayList<>();
        for (String line : r.output().split("\\R")) {
            for (String tok : line.split(",")) {
                try { t.add(Double.parseDouble(tok.trim())); break; } catch (NumberFormatException ignored) { /* next token */ }
            }
        }
        if (t.isEmpty()) return Double.MAX_VALUE;
        double max = t.get(0);                         // gap from the start to the first keyframe
        for (int i = 1; i < t.size(); i++) max = Math.max(max, t.get(i) - t.get(i - 1));
        max = Math.max(max, duration - t.get(t.size() - 1));
        return max;
    }

    public double[][] scan(Path src, int timeoutSeconds, BooleanSupplier cancelled) {
        ProcessRunner.Result r = ProcessRunner.run(FfmpegArgs.scan(ffmpeg(), src), null, timeoutSeconds, cancelled);
        if (r.cancelled()) throw new VideoFailure.Cancelled();
        if (!r.ok()) return new double[][]{new double[0], new double[0], new double[0]};
        return SamplePicker.parseScan(r.output());
    }

    /** Per-frame VMAF of {@code dist} against {@code src} (processed through the same chain). */
    public double[] vmafFrames(Path dist, Path src, ProbeInfo p, Plan plan, RungPlan r, Double ss, Double t, int subsample,
                               Path work, String logName, int timeoutSeconds, BooleanSupplier cancelled) {
        List<String> cmd = FfmpegArgs.vmaf(ffmpeg(), dist, src, p, plan, r, caps(), ss, t, logName, props.getQuality().getVmafThreads(), subsample);
        ProcessRunner.Result res = ProcessRunner.run(cmd, work, timeoutSeconds, cancelled);
        if (res.cancelled()) throw new VideoFailure.Cancelled();
        if (res.timedOut()) throw VideoFailure.transientFailure("VMAF_TIMEOUT", "VMAF timed out");
        Path log = work.resolve(logName);
        if (!res.ok() || !Files.exists(log)) throw VideoFailure.transientFailure("VMAF_FAILED", "VMAF run failed: " + tail(res.output()));
        try {
            double[] f = VmafLog.frameScores(mapper.readTree(log.toFile()));
            if (f.length == 0) throw VideoFailure.transientFailure("VMAF_EMPTY", "VMAF produced no frame scores");
            return f;
        } catch (VideoFailure vf) {
            throw vf;
        } catch (Exception e) {
            throw VideoFailure.transientFailure("VMAF_PARSE", "cannot read the VMAF log", e);
        } finally {
            try { Files.deleteIfExists(log); } catch (Exception ignored) { /* temp dir is removed anyway */ }
        }
    }

    public ProcessRunner.Result exec(List<String> cmd, Path cwd, int timeoutSeconds, BooleanSupplier cancelled) {
        ProcessRunner.Result r = ProcessRunner.run(cmd, cwd, timeoutSeconds, cancelled);
        if (r.cancelled()) throw new VideoFailure.Cancelled();
        if (r.timedOut()) throw VideoFailure.transientFailure("ENCODE_TIMEOUT", "ffmpeg exceeded its time budget");
        return r;
    }

    static String tail(String s) {
        if (s == null) return "";
        String t = s.strip();
        return t.length() <= 300 ? t : t.substring(t.length() - 300);
    }
}
