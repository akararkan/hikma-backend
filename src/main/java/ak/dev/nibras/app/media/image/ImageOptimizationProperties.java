package ak.dev.nibras.app.media.image;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Every threshold, quality bound and variant size of the image optimization pipeline
 * (Nibras_Image_Optimization_Prompt_Enhanced.md §14.1). Bound from {@code nibras.images.*}
 * and overridable by environment — no code change to retune.
 *
 * <p>Spring owns this configuration. The worker receives the relevant slice inside every job
 * message ({@link #workerConfig()}), so the worker never drifts from the API and a config change
 * becomes a new {@link #configHash()} — which, with {@code processingVersion}, is exactly what
 * makes a job identity ({@code imageId, sha256, version, configHash}) change.</p>
 */
@Component
@Getter
@Setter
@ConfigurationProperties(prefix = "nibras.images")
public class ImageOptimizationProperties {

    /** OFF = legacy pipeline only · SHADOW = optimize and store, never serve · ACTIVE = serve (§14.3). */
    private String mode = "OFF";
    /** Share of uploads (by owner hash, so it is sticky per user) that take part, 0–100. */
    private int rolloutPercent = 100;
    /** Bump to write a whole new set of derived files under {@code images/{id}/v{n}/}. */
    private int processingVersion = 1;
    /** Shared secret of the worker ↔ API internal endpoints. Empty disables them. */
    private String internalToken = "";
    /** Keep a private, never-served copy of every original (rule 1). */
    private boolean retainOriginals = true;
    private int claimTimeoutSeconds = 180;
    private int stuckAfterMinutes = 20;
    private int presignMinutes = 15;

    private Limits limits = new Limits();
    private Quality quality = new Quality();
    private Variants variants = new Variants();
    private Retry retry = new Retry();
    private Concurrency concurrency = new Concurrency();

    @Getter @Setter
    public static class Limits {
        private long maxUploadBytes = 26_214_400L;       // 25 MB
        private long maxAvatarBytes = 8_388_608L;        // 8 MB, stricter for avatars
        private long maxPixels = 80_000_000L;            // 80 MP — checked BEFORE a full decode
        private int maxSide = 16_384;
        private int maxFrames = 200;
        private long maxAnimationPixels = 200_000_000L;  // frames × w × h
        private int jobTimeoutSeconds = 60;
        private int uploadsPerUserPerHour = 120;
    }

    @Getter @Setter
    public static class Quality {
        /**
         * The perceptual metric the worker gates on: {@code ssim} (implemented and verified) or {@code ssimulacra2}
         * (extension point — until it is wired into the worker, requesting it falls back to SSIM and the result rows say so).
         */
        private String metric = "ssim";
        private int maxIterations = 5;
        private double noGainThreshold = 0.05;
        private double keepSecondFormatThreshold = 0.08;
        private Codec avif = new Codec(50, 35, 65, 4);
        private Codec webp = new Codec(75, 60, 85, 4);
        private Codec jpeg = new Codec(80, 70, 88, 0);
        /** SSIMULACRA2-scale targets (0–100). Used only when {@code metric=ssimulacra2} actually runs in the worker. */
        private Map<String, Integer> targets = new LinkedHashMap<>(Map.of(
                "thumb", 65, "small", 65, "medium", 70, "large", 75, "full", 75));
        /**
         * SSIM-scale targets (0–1) — the scale the worker really runs today. STARTING VALUES, uncalibrated: they must
         * be tuned on a real corpus with the benchmark before ACTIVE. Scales are never mixed: the worker uses this map
         * for SSIM and {@link #targets} for SSIMULACRA2.
         */
        private Map<String, Double> ssimTargets = new LinkedHashMap<>(Map.of(
                "thumb", 0.935, "thumb2x", 0.94, "small", 0.94, "medium", 0.955, "large", 0.965, "full", 0.97, "share", 0.955));
    }

    @Getter @Setter
    public static class Codec {
        private int start;
        private int min;
        private int max;
        private int effort;
        public Codec() {}
        public Codec(int start, int min, int max, int effort) {
            this.start = start; this.min = min; this.max = max; this.effort = effort;
        }
    }

    @Getter @Setter
    public static class Variants {
        private int thumb = 150;
        private boolean thumbRetina = true;
        private int small = 320;
        private int medium = 640;
        private int large = 1080;
        private int full = 2048;
        private int shareWidth = 1200;
        private int shareHeight = 630;
        private boolean share = true;
        private String shareBackground = "#ffffff";
    }

    @Getter @Setter
    public static class Retry {
        private int maxAttempts = 5;
        /** Seconds before attempt n+1; the last entry repeats. Matches the retry queues' TTLs. */
        private List<Integer> backoffSeconds = new ArrayList<>(List.of(5, 30, 120, 600, 1800));
    }

    @Getter @Setter
    public static class Concurrency {
        private int fastLaneWorkers = 2;
        private int enhanceLaneWorkers = 1;
    }

    // ── mode helpers ─────────────────────────────────────────────────────────

    public boolean off() { return "OFF".equalsIgnoreCase(mode); }
    public boolean shadow() { return "SHADOW".equalsIgnoreCase(mode); }
    public boolean active() { return "ACTIVE".equalsIgnoreCase(mode); }

    /**
     * Sticky per-user rollout: the same owner is always in or always out for a given
     * percentage, so a person never flips between old and new files mid-session.
     */
    public boolean inRollout(UUID ownerId) {
        if (off()) return false;
        if (rolloutPercent >= 100) return true;
        if (rolloutPercent <= 0 || ownerId == null) return false;
        return Math.floorMod(ownerId.hashCode(), 100) < rolloutPercent;
    }

    /**
     * Fingerprint of everything that changes the OUTPUT bytes (quality bounds, targets, sizes,
     * thresholds, limits that reject). Operational knobs (concurrency, timeouts, retries) are not
     * in it: tuning them must not re-process the library.
     */
    public String configHash() {
        StringBuilder sb = new StringBuilder("v").append(processingVersion);
        sb.append("|q:").append(quality.metric).append(',').append(quality.maxIterations)
                .append(',').append(quality.noGainThreshold).append(',').append(quality.keepSecondFormatThreshold);
        for (Codec c : List.of(quality.avif, quality.webp, quality.jpeg)) {
            sb.append('|').append(c.start).append(',').append(c.min).append(',').append(c.max).append(',').append(c.effort);
        }
        quality.targets.entrySet().stream().sorted(Map.Entry.comparingByKey())
                .forEach(e -> sb.append('|').append(e.getKey()).append('=').append(e.getValue()));
        quality.ssimTargets.entrySet().stream().sorted(Map.Entry.comparingByKey())
                .forEach(e -> sb.append("|ssim:").append(e.getKey()).append('=').append(e.getValue()));
        sb.append("|s:").append(variants.thumb).append(',').append(variants.thumbRetina).append(',')
                .append(variants.small).append(',').append(variants.medium).append(',').append(variants.large)
                .append(',').append(variants.full).append(',').append(variants.share).append(',')
                .append(variants.shareWidth).append('x').append(variants.shareHeight).append(',').append(variants.shareBackground);
        sb.append("|l:").append(limits.maxPixels).append(',').append(limits.maxSide).append(',')
                .append(limits.maxFrames).append(',').append(limits.maxAnimationPixels);
        return sha256(sb.toString()).substring(0, 16);
    }

    /** The slice of configuration a worker needs, as plain JSON-able maps. */
    public Map<String, Object> workerConfig() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("processingVersion", processingVersion);
        m.put("configHash", configHash());
        Map<String, Object> lim = new LinkedHashMap<>();
        lim.put("maxPixels", limits.maxPixels);
        lim.put("maxSide", limits.maxSide);
        lim.put("maxFrames", limits.maxFrames);
        lim.put("maxAnimationPixels", limits.maxAnimationPixels);
        lim.put("jobTimeoutSeconds", limits.jobTimeoutSeconds);
        m.put("limits", lim);
        Map<String, Object> q = new LinkedHashMap<>();
        q.put("metric", quality.metric);
        q.put("maxIterations", quality.maxIterations);
        q.put("noGainThreshold", quality.noGainThreshold);
        q.put("keepSecondFormatThreshold", quality.keepSecondFormatThreshold);
        q.put("avif", codec(quality.avif));
        q.put("webp", codec(quality.webp));
        q.put("jpeg", codec(quality.jpeg));
        q.put("targets", quality.targets);
        q.put("ssimTargets", quality.ssimTargets);
        m.put("quality", q);
        Map<String, Object> v = new LinkedHashMap<>();
        v.put("thumb", variants.thumb);
        v.put("thumbRetina", variants.thumbRetina);
        v.put("small", variants.small);
        v.put("medium", variants.medium);
        v.put("large", variants.large);
        v.put("full", variants.full);
        v.put("share", variants.share);
        v.put("shareWidth", variants.shareWidth);
        v.put("shareHeight", variants.shareHeight);
        v.put("shareBackground", variants.shareBackground);
        m.put("variants", v);
        return m;
    }

    private static Map<String, Object> codec(Codec c) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("start", c.start); m.put("min", c.min); m.put("max", c.max); m.put("effort", c.effort);
        return m;
    }

    /** Backoff before the next attempt, in seconds (attempt is 1-based = the attempt that just failed). */
    public int backoffFor(int attempt) {
        List<Integer> b = retry.backoffSeconds;
        if (b == null || b.isEmpty()) return 30;
        return b.get(Math.min(Math.max(attempt, 1), b.size()) - 1);
    }

    static String sha256(String s) {
        try {
            byte[] d = MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(d.length * 2);
            for (byte x : d) hex.append(String.format("%02x", x));
            return hex.toString();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
