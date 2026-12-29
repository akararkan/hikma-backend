package ak.dev.nibras.app.create;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * Create flow settings ({@code nibras.create.*}, docs/create/CREATE_FLOW.md). Every number is a starting value that the
 * spec says to tune from real timings (progress weights, limits, backoff).
 */
@Component
@Getter
@Setter
@ConfigurationProperties(prefix = "nibras.create")
public class CreateProperties {

    /** Master switch: off answers every create endpoint with 404 {@code CREATE_DISABLED}; the legacy create paths are untouched. */
    private boolean enabled = true;

    private Limits limits = new Limits();
    private Progress progress = new Progress();
    private Retry retry = new Retry();
    private Cleanup cleanup = new Cleanup();
    private Sweeper sweeper = new Sweeper();
    private Probe probe = new Probe();
    private Layout layout = new Layout();

    @Getter @Setter
    public static class Limits {
        /** Items per job / post (owner decision §12.4). */
        private int maxItems = 10;
        private int maxActiveJobsPerKind = 5;
        private int createsPerMinute = 20;
        private int maxDrafts = 50;
        private int maxDraftBytes = 64 * 1024;
        /** A Reel's longest video and a story's longest video, seconds (owner decisions §12.9). */
        private int reelMaxSeconds = 90;
        private int storyMaxSeconds = 60;
        /** The video cap after compression (30 MiB, docs/media/VIDEO_COMPRESSION.md). */
        private long videoMaxBytes = 31_457_280L;
        private int altTextMax = 1000;
    }

    /** §5.4: percent of the whole job each phase is worth. Each row must sum to 100 (checked at startup). */
    @Getter @Setter
    public static class Progress {
        private Weights images = new Weights(5, 15, 65, 15);
        private Weights video = new Weights(3, 30, 52, 15);
        /** A job is "determinate" only while compressing (video) or uploading; the server also keeps progress monotonic. */
        private boolean monotonic = true;
    }

    @Getter @Setter
    public static class Weights {
        private int preparing;
        private int compressing;
        private int uploading;
        private int processing;
        public Weights() { }
        public Weights(int preparing, int compressing, int uploading, int processing) {
            this.preparing = preparing; this.compressing = compressing; this.uploading = uploading; this.processing = processing;
        }
        public int sum() { return preparing + compressing + uploading + processing; }
    }

    @Getter @Setter
    public static class Retry {
        private int maxAttempts = 5;
        private int baseBackoffSeconds = 5;
        private int maxBackoffSeconds = 300;
    }

    @Getter @Setter
    public static class Cleanup {
        /** Uploads of a cancelled or finally-failed job are deleted after this long (§5.6 "orphaned blobs"). */
        private int orphanTtlHours = 24;
        private int finishedJobRetentionDays = 30;
        private int draftRetentionDays = 180;
        private int analyticsRetentionDays = 90;
    }

    @Getter @Setter
    public static class Sweeper {
        private boolean enabled = true;
        /** How often active jobs are re-derived from the media pipelines and the moderation workflow. */
        private long intervalMs = 3000;
        private int batch = 50;
        /** A job still UPLOADING with no attach and no activity after this long is failed (retryable). */
        private int idleUploadMinutes = 60;
        /** One SSE progress event per job per this many milliseconds at most. */
        private long progressEventMinIntervalMs = 1000;
    }

    @Getter @Setter
    public static class Probe {
        private int maxBytes = 2 * 1024 * 1024;
        /** Above this a probe refuses the declared video outright (instead of "will be compressed"). */
        private long videoHardMaxBytes = 524_288_000L;
        private int lowResolutionEdge = 400;
        /** Read a video's size with ffprobe from the prefix. Turn off on an API-only deployment ({@code nibras.role=api}): the API never runs FFmpeg. */
        private boolean ffprobeEnabled = true;
    }

    @Getter @Setter
    public static class Layout {
        /** What the server resolves a stored {@code frameRatio} against (EXPAND depends on the viewport). */
        private double referenceWidth = 390;
        private double referenceViewportHeight = 844;
    }

    /** Fails startup on a misconfiguration: every weight row sums to 100 and every limit is sane. */
    @jakarta.annotation.PostConstruct
    public void validate() {
        if (progress.images.sum() != 100) throw new IllegalStateException("nibras.create.progress.weights.images must sum to 100");
        if (progress.video.sum() != 100) throw new IllegalStateException("nibras.create.progress.weights.video must sum to 100");
        if (limits.maxItems < 1 || limits.maxItems > 20) throw new IllegalStateException("nibras.create.limits.max-items must be 1..20");
        if (retry.maxAttempts < 1) throw new IllegalStateException("nibras.create.retry.max-attempts must be >= 1");
    }
}
