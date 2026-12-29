package ak.dev.nibras.app.moderation.workflow;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/**
 * {@code nibras.moderation.workflow.*}. The defaults make the whole feature inert (mode OFF); every number is a
 * hypothesis to tune, none is a guarantee.
 */
@Component
@Getter
@Setter
@ConfigurationProperties(prefix = "nibras.moderation.workflow")
public class WorkflowProperties {

    private WorkflowMode mode = WorkflowMode.OFF;

    /**
     * ENFORCE only. Assets created BEFORE this instant are legacy: they are treated as approved when they have no
     * workflow row (nothing existing disappears). Assets created at or after it are private until approved — including
     * an asset that somehow has no row (fail closed). ENFORCE refuses to start without it.
     */
    private Instant grandfatherBefore;

    /** Surfaces ({@code MediaSurface.configKey()}) the workflow covers; empty = all of them. */
    private List<String> surfaces = new ArrayList<>();

    /** Worker lanes. */
    private int consumers = 2;
    private String workerId = "";

    private Retry retry = new Retry();
    private Outbox outbox = new Outbox();
    private Malware malware = new Malware();
    private Appeal appeal = new Appeal();

    /** Minutes a job may stay RUNNING before the sweeper takes it over. */
    private int stuckAfterMinutes = 15;
    /** A REJECTED asset is kept (restricted, appealable) this long, then purged. 0 disables the purge. */
    private int rejectedRetentionDays = 30;
    /** Admin-facing preview of pending media must be explicitly allowed. */
    private boolean allowBucketCdn = false;

    public boolean covers(String surfaceKey) {
        return surfaces == null || surfaces.isEmpty() || surfaces.contains(surfaceKey);
    }

    @Getter @Setter
    public static class Retry {
        private int maxAttempts = 6;
        /** Back-off before attempt n+1 (seconds); the last value repeats. */
        private int[] backoffSeconds = {5, 30, 120, 600, 1800, 3600};
        /** ± this percentage of random jitter on every delay, so a recovering scorer is not stampeded. */
        private int jitterPercent = 20;
    }

    @Getter @Setter
    public static class Outbox {
        private int batchSize = 50;
        private long intervalMs = 2000;
        private long initialDelayMs = 10_000;
    }

    @Getter @Setter
    public static class Malware {
        /** Off by default: nothing is scanned for malware and the step reports "disabled". */
        private boolean enabled = false;
        private String host = "localhost";
        private int port = 3310;
        private int connectTimeoutMs = 2000;
        private int readTimeoutMs = 60_000;
        private int chunkBytes = 64 * 1024;
        /** Larger than clamd's StreamMaxLength is an ERROR reply, never a pass. */
        private long maxBytes = 100L * 1024 * 1024;
        /** REJECT (default) or REVIEW what clamd flags. */
        private String onInfected = "REJECT";
        /** Enabled-but-unreachable: true = the scan fails (SCAN_FAILED, retried) — never approves. false is refused at startup. */
        private boolean failClosed = true;
    }

    @Getter @Setter
    public static class Appeal {
        private int windowDays = 14;
        private int maxTextLength = 1000;
    }

    /** Fails startup on settings that would silently break the guarantees. */
    public void validate(boolean cdnBucketMode) {
        if (retry.maxAttempts < 1) throw new IllegalStateException("nibras.moderation.workflow.retry.max-attempts must be >= 1");
        if (retry.backoffSeconds == null || retry.backoffSeconds.length == 0) throw new IllegalStateException("retry.backoff-seconds must not be empty");
        if (malware.enabled && !malware.failClosed) throw new IllegalStateException("malware.fail-closed=false is not allowed: a scan failure must never approve");
        if (mode.enforcing() && grandfatherBefore == null)
            throw new IllegalStateException("nibras.moderation.workflow.mode=ENFORCE needs nibras.moderation.workflow.grandfather-before (an ISO-8601 instant: "
                    + "assets older than this are legacy and stay public) — otherwise every existing file would be hidden or every new one would be unprotected");
        if (mode.enforcing() && cdnBucketMode && !allowBucketCdn)
            throw new IllegalStateException("ENFORCE cannot protect quarantined files when media.serving.cdn-mode=BUCKET and the storage backend cannot move objects "
                    + "(the quarantine vault needs server-side copy + list). Use R2/S3 storage, PROXY mode, or set nibras.moderation.workflow.allow-bucket-cdn=true "
                    + "if the bucket is private until approval and you accept the risk.");
    }

    /** Delay before the next attempt after {@code attempt} failed attempts, jittered. */
    public long backoffMillis(int attempt, double random01) {
        int[] b = retry.backoffSeconds;
        long base = b[Math.max(0, Math.min(b.length - 1, attempt - 1))] * 1000L;
        double j = retry.jitterPercent / 100.0;
        double factor = 1.0 + (random01 * 2 - 1) * j;
        return Math.max(1000L, Math.round(base * factor));
    }
}
