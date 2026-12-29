package ak.dev.nibras.app.create.job;

import java.time.Instant;
import java.util.UUID;

/** Row records of {@code publish_jobs} / {@code publish_job_items}. Immutable: updates build a new copy. */
public final class PublishJobModel {

    private PublishJobModel() { }

    public static final java.util.Set<String> KINDS = java.util.Set.of(
            "POST", "REEL", "STORY", "HIGHLIGHT", "AVATAR", "COVER", "CHAT_ATTACHMENT");

    public record JobRow(UUID id, UUID userId, String kind, JobState state, JobState resumeState, String idempotencyKey,
                         int progressPct, int phasePct, String phase, String pausedReason, String failCode, String failHint,
                         String reasonCode, String targetKind, UUID targetId, int attempts, Instant nextAttemptAt,
                         String layoutJson, String payloadJson, UUID draftId, int version,
                         Instant createdAt, Instant updatedAt, Instant finishedAt) {

        public JobRow withState(JobState s) {
            return new JobRow(id, userId, kind, s, resumeState, idempotencyKey, progressPct, phasePct, phase, pausedReason, failCode,
                    failHint, reasonCode, targetKind, targetId, attempts, nextAttemptAt, layoutJson, payloadJson, draftId, version,
                    createdAt, updatedAt, finishedAt);
        }
    }

    public record ItemRow(UUID id, UUID jobId, int position, String mediaKind, Long bytesTotal, long bytesConfirmed, String state,
                          String uploadId, UUID mediaId, UUID imageId, UUID uploadSessionId, String contentHash, Integer width,
                          Integer height, Integer durationMs, String fitMode, double focalX, double focalY, String altText,
                          int compressPct, String failCode) {

        public boolean video() { return "VIDEO".equals(mediaKind); }

        /** The id that names this item's file in the media pipelines (an image-pipeline image id IS the asset id). */
        public UUID assetId() { return mediaId != null ? mediaId : imageId; }
    }

    /** Item states. */
    public static final String I_PENDING = "PENDING", I_UPLOADING = "UPLOADING", I_UPLOADED = "UPLOADED", I_PROCESSING = "PROCESSING",
            I_READY = "READY", I_FAILED = "FAILED", I_REJECTED = "REJECTED";

    /** What the server could observe about one item in the media pipelines. */
    public record Observation(String state, String failCode, Integer width, Integer height, Integer durationMs,
                              Long bytesTotal, Long bytesConfirmed) {
        public static Observation of(String state) { return new Observation(state, null, null, null, null, null, null); }
        public static Observation failed(String code) { return new Observation(I_FAILED, code, null, null, null, null, null); }
        public static Observation rejected() { return new Observation(I_REJECTED, "MODERATION_NOT_APPROVED", null, null, null, null, null); }
    }
}
