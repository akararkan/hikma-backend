package ak.dev.nibras.app.feed.api;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * Response shapes of the feed API (spec §24.1). Ranking scores and internals are never part of these —
 * only {@code reasonCodes}, which exist for explanation and analytics. The server never accepts a story
 * type, score or actor list from the client (§24.3).
 */
public final class FeedDtos {

    private FeedDtos() { }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record FeedPage(String feedSessionId, String requestId, boolean degraded, String surface,
                           List<StoryDto> items, String nextCursor, boolean allCaughtUp, Instant serverTime) { }

    /** One delivered story. {@code kind} is POST for ordinary cards and REELS_UNIT for the Reels carousel. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record StoryDto(String storyId, String kind, String storyType, PostCard post,
                           SocialContextDto socialContext, List<FeaturedCommentDto> featuredComments,
                           List<String> reasonCodes, List<?> reels) { }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record PostCard(String id, String type, String postType, String entityType, Instant createdAt, String language,
                           String textDirection, AuthorCard author, TextBlock text, List<MediaDto> media,
                           Map<String, Object> research, CountsDto counts, ReactionSummary reactionSummary,
                           ViewerState viewerState,
                           // Create flow (docs/create/CREATE_FLOW.md 6.1 and 7.1), additive: null on research/questions and on posts
                           // created before the feature
                           ak.dev.nibras.app.post.dto.PostLayoutDto layout, Boolean commentsOff, Boolean likeCountHidden,
                           Boolean allowDownload) {
        /** The shape before the create flow. */
        public PostCard(String id, String type, String postType, String entityType, Instant createdAt, String language,
                        String textDirection, AuthorCard author, TextBlock text, List<MediaDto> media,
                        Map<String, Object> research, CountsDto counts, ReactionSummary reactionSummary, ViewerState viewerState) {
            this(id, type, postType, entityType, createdAt, language, textDirection, author, text, media, research, counts,
                    reactionSummary, viewerState, null, null, null, null);
        }
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record AuthorCard(String id, String username, String displayName, String avatarUrl, String role,
                             boolean verified, boolean viewerFollows) { }

    public record TextBlock(String preview, boolean isTruncated, String language, String direction) { }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record MediaDto(String type, String url, String hlsUrl, String posterUrl,
                           // Create flow (docs/create/CREATE_FLOW.md 7.1), additive: the item's own shape and the author's display choices
                           Integer width, Integer height, Double aspectRatio, String fitMode,
                           ak.dev.nibras.app.post.dto.FocalPoint focal, String blurHash, String thumbhash, String dominantColor,
                           String altText, Long durationMs,
                           // Media viewer brief (2026-12-26), additive: approved / pending / rejected — clients open only approved items
                           String status) {
        public MediaDto(String type, String url, String hlsUrl, String posterUrl) {
            this(type, url, hlsUrl, posterUrl, null, null, null, null, null, null, null, null, null, null, null);
        }

        /** The shape before {@code status}: no status (clients treat the item as not approved). */
        public MediaDto(String type, String url, String hlsUrl, String posterUrl, Integer width, Integer height,
                        Double aspectRatio, String fitMode, ak.dev.nibras.app.post.dto.FocalPoint focal, String blurHash,
                        String thumbhash, String dominantColor, String altText, Long durationMs) {
            this(type, url, hlsUrl, posterUrl, width, height, aspectRatio, fitMode, focal, blurHash, thumbhash,
                    dominantColor, altText, durationMs, null);
        }
    }

    public record CountsDto(long reactions, long comments, long shares, long saves, long views) { }

    public record ReactionSummary(List<String> topTypes, String viewerReaction, List<String> namedActors) { }

    public record ViewerState(boolean saved, String reaction) { }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record SocialContextDto(String primaryAction, String placement, List<ActorDto> actors,
                                   int totalActorCount, HeadlineDto headline) { }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record ActorDto(String userId, String displayName, String avatarUrl, String relationship) { }

    public record HeadlineDto(String i18nKey, Map<String, Object> params) { }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record FeaturedCommentDto(String commentId, ActorDto author, String text, Instant createdAt,
                                     boolean isSocial, String reason, String language, String textDirection,
                                     Map<String, Long> counts) { }

    // ── request bodies ──────────────────────────────────────────────────────

    public record ImpressionEvent(String eventId, String postId, Integer position, Integer visibleMs,
                                  Integer visiblePct, Integer playMs) { }

    public record ImpressionBatch(String requestId, String surface, List<ImpressionEvent> events) { }

    /**
     * Feedback on a feed item. {@code postId} is the item's id — a post, a research paper or a question (the feed puts every
     * card's id there). {@code contentType} (POST | RESEARCH | QUESTION) is optional: omitted = detected from the id.
     */
    public record FeedbackRequest(String postId, String kind, String scope, String reason, String surface, String contentType) {
        public FeedbackRequest(String postId, String kind, String scope, String reason, String surface) {
            this(postId, kind, scope, reason, surface, null);
        }
    }

    public record MuteActorRequest(String actorId) { }

    public record ActivitySharingDto(String shareActivityWith, Boolean shareLikes, Boolean shareComments,
                                     Boolean shareShares) { }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record ReasonDto(String code, String i18nKey, Map<String, Object> params) { }

    /** {@code contentType}: POST | RESEARCH | QUESTION — what {@code postId} refers to. */
    public record WhySeeingThis(String postId, List<ReasonDto> reasons, List<ControlDto> controls, String contentType) {
        public WhySeeingThis(String postId, List<ReasonDto> reasons, List<ControlDto> controls) { this(postId, reasons, controls, "POST"); }
    }

    public record ControlDto(String id, String i18nKey, Map<String, Object> params) { }

    public record ReactorDto(String userId, String displayName, String avatarUrl, String reaction,
                             String relationship, boolean viewerFollows) { }

    public record ReactorsPage(List<ReactorDto> items, int total, String nextCursor) { }
}
