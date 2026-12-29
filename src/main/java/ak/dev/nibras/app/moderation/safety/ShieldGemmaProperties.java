package ak.dev.nibras.app.moderation.safety;

import jakarta.annotation.PostConstruct;
import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * {@code nibras.moderation.shieldgemma.*} (spec §4.2). The service does not exist on a developer machine, so the
 * defaults make the whole layer inert: {@code enabled=false}. Inconsistent combinations fail startup rather than
 * silently running a weaker safety design (e.g. FULL mode with the service disabled).
 */
@Component
@Getter
@Setter
@ConfigurationProperties(prefix = "nibras.moderation.shieldgemma")
public class ShieldGemmaProperties {

    private boolean enabled = false;
    private SafetyMode mode = SafetyMode.SHADOW;
    private String baseUrl = "http://localhost:8001";
    /** Sent as {@code X-API-Key} — the repo's convention for its internal AI containers. */
    private String apiKey = "";
    private long connectTimeoutMs = 2000;
    private long imageTimeoutMs = 60_000;
    private int maxAttempts = 2;
    private long retryBackoffMs = 500;
    /** Bulkhead: concurrent calls into the service. Start at 1 per GPU. */
    private int maxInflight = 1;
    private long bulkheadWaitMs = 30_000;
    private int circuitWindow = 20;
    private int circuitFailureRatePercent = 50;
    private long circuitOpenMs = 15_000;
    private DegradedMode degradedMode = DegradedMode.HOLD;
    private String policyPack = "default-v1";

    /** SHADOW: share of eligible items that are scanned (1.0 = all). */
    private double shadowSampleRate = 1.0;
    /** ESCALATION: random monitoring sample of items the first model cleared (spec: 5–10 %). */
    private double monitoringSampleRate = 0.05;
    /** First model VERY_HIGH ⇒ skip the second opinion on non-required surfaces (saves capacity). */
    private boolean skipWhenFirstVeryHigh = true;
    /**
     * Surfaces (MediaSurface.configKey) where ShieldGemma 2 is REQUIRED and the asset stays hidden until it answers:
     * avatars, covers, thumbnails (spec §5.2). Everywhere else content stays visible while it is scanned and is taken
     * down afterwards if the fusion says so — an availability-first compromise the owner may tighten.
     */
    private List<String> requiredSurfaces = new ArrayList<>(
            List.of("avatar", "profile-cover", "research-promo-thumb", "research-cover"));
    /** Never scanned: private correspondence is not put in front of a second model queue or humans (mirrors the existing chat exemption). */
    private List<String> skipSurfaces = new ArrayList<>(List.of("chat-media", "voice", "document", "sound-audio"));

    private int maxImagesPerRequest = 4;
    /** Longest edge sent to the service; the model works at ~896 px, so more bytes buy nothing. */
    private int prescaleMaxDim = 896;
    private long maxSourceBytes = 12L * 1024 * 1024;

    private Queue queue = new Queue();
    private Video video = new Video();
    private Cache cache = new Cache();
    /** Rows older than this (terminal states) are deleted by the sweeper. 0 = keep forever. */
    private int retentionDays = 180;

    @Getter @Setter
    public static class Queue {
        private int maxAttempts = 5;
        /** Seconds before attempt n+1 (index n-1); keep in step with SafetyQueueConfig TTLs. */
        private int[] backoffSeconds = {10, 60, 300, 900, 1800};
        /** A PENDING asset with no result for this long is re-published by the sweeper. */
        private int stuckAfterMinutes = 15;
    }

    @Getter @Setter
    public static class Video {
        /** Hard cap on frames sent to ShieldGemma 2 per video (spec §7: 12–24). */
        private int maxFrames = 16;
        /** One coverage frame every N seconds (spec §7: 2–3). */
        private double coverageIntervalSec = 3.0;
        /** Top suspicious first-model segments contributing a peak frame. */
        private int peakFrames = 3;
        private boolean sceneChange = false;
        /** Total wall-clock seconds one video may spend in ShieldGemma 2. */
        private int timeBudgetSec = 120;
        /** A category is "sustained" when at least K evaluated frames reach the band (spec §7.5). */
        private int sustainedFrames = 2;
        /** Frames closer than this to an already-picked frame are dropped as redundant. */
        private double minGapSec = 0.5;
        private int frameMaxDim = 896;
        private int ffmpegTimeoutSec = 30;
        /** Largest rendition (bytes) downloaded to disk for frame extraction. */
        private long maxVideoBytes = 200L * 1024 * 1024;
    }

    @Getter @Setter
    public static class Cache {
        private boolean enabled = true;
        private int ttlHours = 24 * 30;
    }

    /** The layer does anything at all. */
    public boolean active() { return enabled && mode != SafetyMode.OFF; }

    public boolean surfaceRequired(String surface) { return surface != null && requiredSurfaces.contains(surface); }
    public boolean surfaceSkipped(String surface) { return surface != null && skipSurfaces.contains(surface); }

    @PostConstruct
    void validate() {
        if (mode == null) throw new IllegalStateException("nibras.moderation.shieldgemma.mode is required (OFF|SHADOW|ESCALATION|FULL)");
        if (mode.enforcing() && !enabled) {
            throw new IllegalStateException("nibras.moderation.shieldgemma.mode=" + mode
                    + " requires nibras.moderation.shieldgemma.enabled=true (refusing to run an enforcing mode with the service disabled)");
        }
        if (enabled && (baseUrl == null || baseUrl.isBlank())) {
            throw new IllegalStateException("nibras.moderation.shieldgemma.base-url is required when enabled");
        }
        if (enabled && mode != SafetyMode.OFF && (apiKey == null || apiKey.isBlank()) && mode.enforcing()) {
            throw new IllegalStateException("nibras.moderation.shieldgemma.api-key is required for an enforcing mode");
        }
        rate("shadow-sample-rate", shadowSampleRate);
        rate("monitoring-sample-rate", monitoringSampleRate);
        if (maxInflight < 1) throw new IllegalStateException("nibras.moderation.shieldgemma.max-inflight must be >= 1");
        if (maxImagesPerRequest < 1 || maxImagesPerRequest > 4) {
            throw new IllegalStateException("nibras.moderation.shieldgemma.max-images-per-request must be 1..4");
        }
        if (video.maxFrames < 1 || video.sustainedFrames < 1 || video.sustainedFrames > video.maxFrames) {
            throw new IllegalStateException("nibras.moderation.shieldgemma.video: sustained-frames must be 1..max-frames");
        }
        if (video.coverageIntervalSec <= 0) throw new IllegalStateException("nibras.moderation.shieldgemma.video.coverage-interval-sec must be > 0");
        if (queue.maxAttempts < 1 || queue.backoffSeconds == null || queue.backoffSeconds.length < 1) {
            throw new IllegalStateException("nibras.moderation.shieldgemma.queue: max-attempts >= 1 and backoff-seconds required");
        }
        for (String s : requiredSurfaces) {
            if (skipSurfaces.contains(s)) throw new IllegalStateException("surface '" + s + "' is both required and skipped");
        }
    }

    private static void rate(String name, double v) {
        if (v < 0 || v > 1) throw new IllegalStateException("nibras.moderation.shieldgemma." + name + " must be within 0..1");
    }
}
