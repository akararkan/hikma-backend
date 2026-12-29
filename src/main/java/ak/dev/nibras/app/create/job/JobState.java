package ak.dev.nibras.app.create.job;

import java.util.EnumMap;
import java.util.EnumSet;
import java.util.Map;
import java.util.Set;

/**
 * The publish-job state machine (spec §5.3, docs/create/CREATE_FLOW.md §2.1). ONLY the transitions in {@link #ALLOWED}
 * are legal: the service refuses and logs anything else.
 */
public enum JobState {
    DRAFT("job.draft", Progress.NONE),
    PREPARING("job.preparing", Progress.INDETERMINATE),
    COMPRESSING("job.compressing", Progress.DETERMINATE_VIDEO),
    UPLOADING("job.uploading", Progress.DETERMINATE),
    PROCESSING("job.processing", Progress.INDETERMINATE),
    MODERATION_PENDING("job.review", Progress.INDETERMINATE),
    PUBLISHED("job.published", Progress.COMPLETE),
    PAUSED("job.paused", Progress.FROZEN),
    FAILED_RETRYABLE("job.failedRetry", Progress.FROZEN),
    FAILED_FINAL("job.failedFinal", Progress.NONE),
    REJECTED("job.rejected", Progress.NONE),
    CANCELLED("job.cancelled", Progress.NONE);

    /** How the bar behaves in a state. {@code DETERMINATE_VIDEO}: a percent for video, a labeled indeterminate bar for images. */
    public enum Progress { NONE, INDETERMINATE, DETERMINATE, DETERMINATE_VIDEO, COMPLETE, FROZEN }

    public final String label;
    public final Progress progress;

    JobState(String label, Progress progress) { this.label = label; this.progress = progress; }

    public static final Map<JobState, Set<JobState>> ALLOWED = new EnumMap<>(JobState.class);

    static {
        ALLOWED.put(DRAFT, EnumSet.of(PREPARING, CANCELLED));
        ALLOWED.put(PREPARING, EnumSet.of(COMPRESSING, UPLOADING, PAUSED, FAILED_RETRYABLE, FAILED_FINAL, CANCELLED));
        ALLOWED.put(COMPRESSING, EnumSet.of(UPLOADING, PAUSED, FAILED_RETRYABLE, FAILED_FINAL, CANCELLED));
        ALLOWED.put(UPLOADING, EnumSet.of(PROCESSING, PAUSED, FAILED_RETRYABLE, FAILED_FINAL, CANCELLED));
        ALLOWED.put(PAUSED, EnumSet.of(PREPARING, COMPRESSING, UPLOADING, FAILED_RETRYABLE, CANCELLED));
        ALLOWED.put(PROCESSING, EnumSet.of(MODERATION_PENDING, PUBLISHED, FAILED_RETRYABLE, FAILED_FINAL, REJECTED, CANCELLED));
        ALLOWED.put(MODERATION_PENDING, EnumSet.of(PUBLISHED, REJECTED, FAILED_RETRYABLE, CANCELLED));
        ALLOWED.put(FAILED_RETRYABLE, EnumSet.of(PREPARING, UPLOADING, PROCESSING, FAILED_FINAL, CANCELLED));
        ALLOWED.put(FAILED_FINAL, EnumSet.of(CANCELLED));
        ALLOWED.put(REJECTED, EnumSet.of(CANCELLED));
        ALLOWED.put(PUBLISHED, EnumSet.noneOf(JobState.class));
        ALLOWED.put(CANCELLED, EnumSet.noneOf(JobState.class));
    }

    public boolean canMoveTo(JobState next) { return next != null && ALLOWED.get(this).contains(next); }

    public boolean terminal() { return this == PUBLISHED || this == CANCELLED; }

    /** No further automatic movement without user action (the sweeper leaves these alone). */
    public boolean settled() {
        return this == PUBLISHED || this == CANCELLED || this == REJECTED || this == FAILED_FINAL
                || this == DRAFT || this == PAUSED || this == FAILED_RETRYABLE;
    }

    /** States the server itself keeps moving from pipeline state. */
    public boolean serverDriven() { return this == UPLOADING || this == PROCESSING || this == MODERATION_PENDING; }

    /** States that count as an unfinished job for the per-kind cap. */
    public boolean active() { return !terminal() && this != REJECTED && this != FAILED_FINAL; }

    /** The states a client may report itself. */
    public boolean clientPhase() { return this == PREPARING || this == COMPRESSING || this == UPLOADING; }

    public static Set<JobState> finished() { return EnumSet.of(PUBLISHED, CANCELLED, REJECTED, FAILED_FINAL); }
}
