package ak.dev.nibras.app.media.video;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/**
 * Every limit, threshold and quality target of the quality-first video pipeline
 * (Nibras_Video_Compression_Prompt.md §3, §4, §5, §13, §15). Bound from {@code nibras.video.*}; every value is
 * overridable by environment (relaxed binding, e.g. {@code NIBRAS_VIDEO_LIMITS_MAX_UPLOAD_BYTES}), no code change to retune.
 *
 * <p>The VMAF targets are <b>starting values</b> (spec §5.1): they must be calibrated with a human visual review of a
 * representative corpus before production. {@link #configHash()} changes whenever anything that influences the encoded
 * bytes changes — with {@code processingVersion} that is the job identity (spec §10.4).</p>
 */
@Component
@Getter
@Setter
@ConfigurationProperties(prefix = "nibras.video")
public class VideoProperties {

    /** OFF = legacy pipeline only · SHADOW = process and store, keep serving the legacy files · ACTIVE = serve the result. */
    private String mode = "OFF";
    /** Share of uploads (sticky per owner) that take part, 0–100. */
    private int rolloutPercent = 100;
    private int processingVersion = 1;
    private String cdnBaseUrl = "";
    private int claimTimeoutSeconds = 900;
    private int stuckAfterMinutes = 30;
    private int presignMinutes = 30;

    private Limits limits = new Limits();
    private SizePolicy sizePolicy = new SizePolicy();
    private int topRungCap = 1080;
    /** ACTIVE: once the new MP4 is READY, remove the legacy PUBLIC copy of the original (rule: never serve the original). The proxy heals old links to the best rendition. */
    private boolean removePublicOriginal = true;
    private Map<String, UseCase> useCases = defaultUseCases();
    private Quality quality = new Quality();
    private Audio audio = new Audio();
    private Hls hls = new Hls();
    private Promotion promotion = new Promotion();
    private Originals originals = new Originals();
    private Poster poster = new Poster();
    private Retry retry = new Retry();
    private Worker worker = new Worker();

    // ═══════════════════════════════════════════════════════════════════════
    @Getter @Setter
    public static class Limits {
        /** 30 MiB = 31,457,280 bytes. A file of exactly this size is accepted; one byte more is rejected (§3.1). */
        private long maxUploadBytes = 31_457_280L;
        /** Master switch of the NEW-upload size rule. Legacy files above the limit are never touched (§15.2). */
        private boolean enforce = true;
        private int maxWidth = 3840;
        private int maxHeight = 2160;
        private double maxFps = 120;
        private long maxFrames = 36_000;
        private int maxStreams = 16;
        /** Encode timeout = max(minSeconds, factor × duration), never above the hard ceiling. */
        private int jobTimeoutFactor = 8;
        private int jobTimeoutMinSeconds = 120;
        private int jobHardCeilingSeconds = 1800;
        /** Oversize attempts one user may make per hour before being rate-limited (§3.2). */
        private int oversizeAttemptsPerHour = 20;
        private int uploadsPerUserPerHour = 60;
        /** Slack over the limit that the multipart pre-check allows for headers/boundaries before the exact check. */
        private long multipartOverheadBytes = 1_048_576L;
    }

    @Getter @Setter
    public static class SizePolicy {
        private long remuxBelowBytes = 3_145_728L;
        private double noGainThreshold = 0.10;
        private double bppTarget = 0.09;
        private double bppFloor = 0.05;
        private double compatibilityTranscodeMaxSizeFactor = 1.2;
        /** A source whose bits-per-pixel is at or below target × this stays as it is (remux). */
        private double efficientBppFactor = 1.0;
        /** A clip this short is a single rendition, never a ladder (§4.2). */
        private double shortClipSeconds = 3.0;
        /** Lower ladder rungs are produced only for sources at least this many pixels on the short edge. */
        private int ladderMinShortEdge = 480;
    }

    @Getter @Setter
    public static class UseCase {
        private Integer maxDurationS;
        /** Per-use-case upload limit; null = {@link Limits#maxUploadBytes}. */
        private Long maxUploadBytes;
        private boolean singleRendition;
        public UseCase() { }
        public UseCase(Integer maxDurationS, boolean singleRendition) { this.maxDurationS = maxDurationS; this.singleRendition = singleRendition; }
    }

    static Map<String, UseCase> defaultUseCases() {
        Map<String, UseCase> m = new LinkedHashMap<>();
        m.put("reel", new UseCase(180, false));
        m.put("post", new UseCase(300, false));
        m.put("story", new UseCase(60, false));
        m.put("chat", new UseCase(300, true));
        m.put("research", new UseCase(300, false));
        return m;
    }

    @Getter @Setter
    public static class Quality {
        private String metric = "vmaf";
        private int maxIterations = 5;
        /** Mean VMAF target per rung (short edge). Starting values, to be calibrated (§5.1). */
        private Map<String, Double> targets = new LinkedHashMap<>(Map.of(
                "r1080", 95.0, "r720", 95.0, "r480", 93.0, "r360", 90.0, "r240", 87.0));
        /** Worst-1 % guard per rung. */
        private Map<String, Double> worst1pct = new LinkedHashMap<>(Map.of(
                "r1080", 85.0, "r720", 85.0, "r480", 80.0, "r360", 75.0, "r240", 70.0));
        private H264 h264 = new H264();
        private Av1 av1 = new Av1();
        /** Sample chunks for the CRF search (§5.3): count and seconds each; videos shorter than 2× chunk use the whole file. */
        private int sampleChunks = 3;
        private double sampleChunkSeconds = 6.0;
        /** Frames are subsampled in the final verify for videos longer than this (dense subset, §5.3 step 4). */
        private double fullVerifyMaxSeconds = 20.0;
        private int vmafThreads = 4;
        /** Guard against a rung reaching VMAF only by exploding the size: keep search bounded by the source bitrate. */
        private double maxBitrateVsSource = 1.0;
    }

    @Getter @Setter
    public static class H264 {
        private int crf = 20;
        private int minCrf = 16;
        private int maxCrf = 23;
        /**
         * Highest CRF a COMPATIBILITY transcode (HEVC/HDR/VFR/rotated source → H.264) may use. H.264 needs more bytes than the
         * HEVC it replaces at the same look, so within the normal 16–23 range the result can overshoot the size factor; the
         * quality gate (VMAF) — not this number — still decides, this only lets the search go further when the gate has room.
         */
        private int compatMaxCrf = 30;
        private String preset = "slow";
        private String fastLanePreset = "medium";
        private int keyframeSeconds = 2;
    }

    @Getter @Setter
    public static class Av1 {
        private int crf = 30;
        private int minCrf = 26;
        private int maxCrf = 36;
        private int preset = 6;
    }

    @Getter @Setter
    public static class Audio {
        private int copyIfAacAtLeastKbps = 128;
        private int aacBitrateKbps = 160;
        private int monoBitrateKbps = 96;
        private boolean loudnorm = false;
    }

    @Getter @Setter
    public static class Hls {
        private boolean enabled = true;
        private int segmentSeconds = 2;
        /** A remuxed source joins the HLS ladder only if its keyframe gaps stay under this (aligned segments). */
        private double maxRemuxKeyframeGapSeconds = 2.5;
        /**
         * BF3: secret for the short-lived playback tokens on the caption-aware master / subtitle playlists
         * ({@code ?t=}). Falls back to {@code media.serving.signing-secret}; if both are empty a random per-process
         * secret is used (tokens then only verify on the instance that issued them — set this in multi-instance setups).
         */
        private String playbackTokenSecret = "";
        /** Lifetime of a playback token: long enough to watch the longest allowed video several times. */
        private int playbackTokenTtlMinutes = 360;
    }

    @Getter @Setter
    public static class Promotion {
        private boolean enabled = false;
        private long av1ViewThreshold = 1000;
        private int batchSize = 5;
    }

    @Getter @Setter
    public static class Originals {
        /** keep | archive-after-days | delete-after-days (§11). Default keep: inputs are ≤ 30 MiB, affordable. */
        private String retention = "keep";
        private int days = 0;
    }

    @Getter @Setter
    public static class Poster {
        private int candidates = 12;
        private double windowSeconds = 6.0;
        /** Frames darker than this mean luma (0-255) are discarded as "black". */
        private double blackLumaMax = 24.0;
    }

    @Getter @Setter
    public static class Retry {
        private int maxAttempts = 5;
    }

    @Getter @Setter
    public static class Worker {
        /** Run the consumers in THIS process. API-only deployments leave it false (rule: the API never runs FFmpeg). */
        private boolean enabled = false;
        private int fastWorkers = 1;
        private int enhanceWorkers = 1;
        private int promotionWorkers = 1;
        private String tmpDir = "";
        /** Where the generated HDR tone-mapping LUTs are cached. Blank: {@code <java.io.tmpdir>/nibras-hdr-luts}. */
        private String hdrLutDir = "";
        private int tmpMaxMb = 1024;
        private String ffmpegBin = "";
        private String ffprobeBin = "";
        /** Pin check: log a warning when the running ffmpeg is not at least this major version. */
        private int minFfmpegMajor = 6;
    }

    // ═══════════════════════════════════════════════════════════════════════

    public boolean off() { return !"SHADOW".equalsIgnoreCase(mode) && !"ACTIVE".equalsIgnoreCase(mode); }
    public boolean shadow() { return "SHADOW".equalsIgnoreCase(mode); }
    public boolean active() { return "ACTIVE".equalsIgnoreCase(mode); }

    /** Sticky per owner: the same user is always in or out for a given percentage. */
    public boolean inRollout(UUID ownerId) {
        if (off()) return false;
        if (rolloutPercent >= 100) return true;
        if (rolloutPercent <= 0 || ownerId == null) return false;
        return Math.floorMod(ownerId.hashCode(), 100) < rolloutPercent;
    }

    /** The upload limit for one use case (§3, per-use-case override, default the global 30 MiB). */
    /**
     * The largest video size ANY use case may upload. The stream-level guard does not know the use case (it is in a different
     * multipart field), so it aborts only past this — never a legitimate upload; the exact per-use-case check follows.
     */
    public long largestUploadBytes() {
        long max = limits.maxUploadBytes;
        for (UseCase uc : useCases.values()) if (uc != null && uc.maxUploadBytes != null) max = Math.max(max, uc.maxUploadBytes);
        return max;
    }

    public long maxUploadBytesFor(String useCase) {
        UseCase uc = useCase == null ? null : useCases.get(useCase.toLowerCase(Locale.ROOT));
        return uc != null && uc.maxUploadBytes != null ? uc.maxUploadBytes : limits.maxUploadBytes;
    }

    public Integer maxDurationSFor(String useCase) {
        UseCase uc = useCase == null ? null : useCases.get(useCase.toLowerCase(Locale.ROOT));
        return uc == null ? null : uc.maxDurationS;
    }

    public boolean singleRenditionFor(String useCase) {
        UseCase uc = useCase == null ? null : useCases.get(useCase.toLowerCase(Locale.ROOT));
        return uc != null && uc.singleRendition;
    }

    /** Target for a rung: {@code r1080} … {@code r240}; intermediate sizes use the nearest ladder step at or below. */
    public double targetFor(int rung) { return lookup(quality.targets, rung, 95.0); }
    public double worst1For(int rung) { return lookup(quality.worst1pct, rung, 85.0); }

    private static double lookup(Map<String, Double> m, int rung, double fallback) {
        int[] steps = {1080, 720, 480, 360, 240};
        for (int s : steps) {
            if (rung >= s) { Double v = m.get("r" + s); return v == null ? fallback : v; }
        }
        Double v = m.get("r240");
        return v == null ? fallback : v;
    }

    /** Stable fingerprint of everything that changes the produced bytes or the decision (job identity). */
    public String configHash() {
        StringBuilder sb = new StringBuilder("v").append(processingVersion);
        sb.append("|q:").append(quality.metric).append(',').append(quality.maxIterations).append(',').append(quality.sampleChunks)
                .append(',').append(quality.sampleChunkSeconds).append(',').append(quality.fullVerifyMaxSeconds);
        new java.util.TreeMap<>(quality.targets).forEach((k, v) -> sb.append('|').append(k).append('=').append(v));
        new java.util.TreeMap<>(quality.worst1pct).forEach((k, v) -> sb.append('|').append(k).append('~').append(v));
        sb.append("|h264:").append(quality.h264.crf).append(',').append(quality.h264.minCrf).append(',').append(quality.h264.maxCrf)
                .append(',').append(quality.h264.preset).append(',').append(quality.h264.fastLanePreset).append(',').append(quality.h264.keyframeSeconds);
        sb.append("|av1:").append(quality.av1.crf).append(',').append(quality.av1.minCrf).append(',').append(quality.av1.maxCrf).append(',').append(quality.av1.preset);
        sb.append("|sz:").append(sizePolicy.remuxBelowBytes).append(',').append(sizePolicy.noGainThreshold).append(',').append(sizePolicy.bppTarget)
                .append(',').append(sizePolicy.bppFloor).append(',').append(sizePolicy.compatibilityTranscodeMaxSizeFactor)
                .append(',').append(sizePolicy.shortClipSeconds).append(',').append(sizePolicy.ladderMinShortEdge);
        sb.append("|top:").append(topRungCap);
        sb.append("|a:").append(audio.copyIfAacAtLeastKbps).append(',').append(audio.aacBitrateKbps).append(',').append(audio.monoBitrateKbps).append(',').append(audio.loudnorm);
        sb.append("|hls:").append(hls.enabled).append(',').append(hls.segmentSeconds);
        return sha256Hex(sb.toString()).substring(0, 16);
    }

    /** Fails startup on an inconsistent configuration (bands out of order, limits that cannot work). */
    @jakarta.annotation.PostConstruct
    void validate() {
        if (limits.maxUploadBytes <= 0) throw new IllegalStateException("nibras.video.limits.max-upload-bytes must be > 0");
        if (quality.h264.minCrf > quality.h264.crf || quality.h264.crf > quality.h264.maxCrf)
            throw new IllegalStateException("nibras.video.quality.h264 crf must satisfy min-crf <= crf <= max-crf");
        if (quality.maxIterations < 1 || quality.maxIterations > 8)
            throw new IllegalStateException("nibras.video.quality.max-iterations must be 1..8");
        if (sizePolicy.bppFloor > sizePolicy.bppTarget)
            throw new IllegalStateException("nibras.video.size-policy.bpp-floor must be <= bpp-target");
        if (sizePolicy.noGainThreshold < 0 || sizePolicy.noGainThreshold >= 1)
            throw new IllegalStateException("nibras.video.size-policy.no-gain-threshold must be in [0,1)");
        if (!java.util.Set.of("OFF", "SHADOW", "ACTIVE").contains(mode == null ? "" : mode.toUpperCase(Locale.ROOT)))
            throw new IllegalStateException("nibras.video.mode must be OFF, SHADOW or ACTIVE");
    }

    static String sha256Hex(String s) {
        try {
            byte[] d = MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder();
            for (byte b : d) hex.append(String.format("%02x", b));
            return hex.toString();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** Defensive copy used by tests to tweak a field without touching the Spring bean. */
    public static VideoProperties defaults() {
        VideoProperties p = new VideoProperties();
        p.useCases = new HashMap<>(defaultUseCases());
        return p;
    }
}
