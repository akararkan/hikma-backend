package ak.dev.nibras.app.create.job;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** Request and response shapes of the publish-job API (docs/create/CREATE_FLOW.md §2). */
public final class PublishJobDtos {

    private PublishJobDtos() { }

    // ── requests ──────────────────────────────────────────────────────────────

    public record Focal(Double x, Double y) { }

    public record ItemSpec(String mediaKind, Long bytesTotal, Integer width, Integer height, Integer durationMs, String contentHash,
                           String fitMode, Focal focal, String altText, UUID mediaId) { }

    public record LayoutSpec(String mode, String frameMode) { }

    public record PostSpec(String postType, String visibility, String text, Integer topicId, String locationName,
                           Double locationLat, Double locationLng, UUID soundId, String audioTrackName,
                           Boolean allowDownload, Boolean commentsOff, Boolean hideLikeCount) { }

    public record StorySpec(String storyType, String visibility, String textContent, Integer lifetimeHours, String fitMode) { }

    public record HighlightSpec(String title, List<UUID> storyIds, UUID coverStoryId) { }

    public record ChatSpec(UUID conversationId, UUID attachmentId) { }

    public record CreateJobRequest(String kind, List<ItemSpec> items, LayoutSpec layout, PostSpec post, StorySpec story,
                                   HighlightSpec highlight, ChatSpec chat, UUID draftId, Boolean autoStart) { }

    public record AttachRequest(UUID mediaId, UUID imageId, UUID uploadSessionId, Long bytesTotal, String contentHash,
                                Integer width, Integer height) { }

    public record PhaseRequest(String phase, Integer progressPct, Integer itemPosition, String failCode) { }

    public record PauseRequest(String reason) { }

    // ── responses ─────────────────────────────────────────────────────────────

    public record FocalView(double x, double y) { }

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record ItemView(int position, String mediaKind, String state, Long bytesTotal, long bytesConfirmed, UUID mediaId,
                           UUID imageId, UUID uploadSessionId, String contentHash, Integer width, Integer height, Integer durationMs,
                           String fitMode, FocalView focal, String altText, String failCode) { }

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record LayoutView(String mode, String frameMode, Double frameRatio, int version) { }

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record JobView(UUID id, String kind, String state, String label, String progressType, int progressPct, String phase,
                          String pausedReason, String failCode, String failHint, boolean retryable, String targetKind, UUID targetId,
                          String reasonCode, List<String> allowedActions, LayoutView layout, UUID draftId, List<ItemView> items,
                          Instant createdAt, Instant updatedAt, Instant finishedAt) { }

    public record JobPage(List<JobView> items, String nextCursor) { }

    /** {@code created} is false when an idempotent replay returned an existing job. */
    public record CreateResult(JobView job, boolean created) { }
}
