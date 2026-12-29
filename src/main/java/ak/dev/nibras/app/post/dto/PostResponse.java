package ak.dev.nibras.app.post.dto;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Read model for a single post. Flattens the canonical Cassandra row
 * and embeds the author profile so the frontend renders without a
 * second round-trip.
 *
 * <p>{@code savedAt} and {@code savedCollectionName} are populated only
 * when this response is built from a saved-posts list endpoint
 * (e.g. {@code GET /api/v1/posts/users/{userId}/saves}). On every other
 * endpoint they are {@code null}.</p>
 */
public record PostResponse(
        UUID    id,
        UUID    authorId,
        AuthorSummary author,
        String  postType,
        String  status,
        String  visibility,
        String  textContent,
        String  audioTrackUrl,
        String  audioTrackName,
        String  locationName,
        Double  locationLat,
        Double  locationLng,
        UUID    sharedPostId,
        String  shareLink,
        List<String> mediaUrls,
        List<String> mediaTypes,
        /** Server-generated poster frame (JPEG) for the first VIDEO media; null otherwise. */
        String  thumbnailUrl,
        /** Rich media descriptors (variant URLs, processing state); null when the post has no media. */
        List<PostMediaDto> media,
        // ── Live denormalised counters from post_counters (Cassandra) ────
        long    reactionCount,
        long    commentCount,
        long    viewCount,
        long    saveCount,
        long    shareCount,
        // ── Viewer-relative flags (so the heart / bookmark icons render correctly) ──
        boolean likedByMe,
        boolean savedByMe,
        Instant createdAt,
        Instant updatedAt,
        // ── Only populated by saved-list endpoints; null elsewhere ───────
        /** When the viewer bookmarked this post. */
        Instant savedAt,
        /** Collection / folder name on the save row ({@code "Default"} when none was set). */
        String  savedCollectionName,
        // ── Taxonomy ─────────────────────────────────────────────────────
        /** Topic the post is filed under; {@code topic} carries its names (null if the topic is hidden). */
        Integer topicId,
        ak.dev.nibras.app.knowledge.topics.TopicRef topic,
        // ── Create flow (docs/create/CREATE_FLOW.md section 7.1); null on posts created before it ─────
        /** How the media is framed in the feed. */
        PostLayoutDto layout,
        // ── Creator's per-post choices (docs/create/CREATE_FLOW.md section 6.1) ─────────────────────────────────────────
        /** Comments are turned off: existing ones stay readable, new ones are refused with COMMENTS_DISABLED. */
        Boolean commentsOff,
        /** The like count is hidden from everyone but the author ({@code reactionCount} is then 0; likes still work). */
        Boolean likeCountHidden,
        /** The creator allows downloads of this post's video. */
        Boolean allowDownload,
        // RBAC (docs/security/RBAC.md): what the VIEWER may do with this post
        /** edit/delete = the author only; canModerate = a platform ADMIN (take down / restore, never an edit). */
        ak.dev.nibras.app.common.security.ContentAccessPolicy.Capabilities capabilities
) {
    /** The shape before the capabilities were added (creator settings included). */
    public PostResponse(UUID id, UUID authorId, AuthorSummary author, String postType, String status, String visibility,
                        String textContent, String audioTrackUrl, String audioTrackName, String locationName, Double locationLat,
                        Double locationLng, UUID sharedPostId, String shareLink, List<String> mediaUrls, List<String> mediaTypes,
                        String thumbnailUrl, List<PostMediaDto> media, long reactionCount, long commentCount, long viewCount,
                        long saveCount, long shareCount, boolean likedByMe, boolean savedByMe, Instant createdAt, Instant updatedAt,
                        Instant savedAt, String savedCollectionName, Integer topicId,
                        ak.dev.nibras.app.knowledge.topics.TopicRef topic, PostLayoutDto layout, Boolean commentsOff,
                        Boolean likeCountHidden, Boolean allowDownload) {
        this(id, authorId, author, postType, status, visibility, textContent, audioTrackUrl, audioTrackName, locationName,
                locationLat, locationLng, sharedPostId, shareLink, mediaUrls, mediaTypes, thumbnailUrl, media, reactionCount,
                commentCount, viewCount, saveCount, shareCount, likedByMe, savedByMe, createdAt, updatedAt, savedAt,
                savedCollectionName, topicId, topic, layout, commentsOff, likeCountHidden, allowDownload, null);
    }


    /** The shape before the creator's settings were added. Keeps older construction sites source-compatible. */
    public PostResponse(UUID id, UUID authorId, AuthorSummary author, String postType, String status, String visibility,
                        String textContent, String audioTrackUrl, String audioTrackName, String locationName, Double locationLat,
                        Double locationLng, UUID sharedPostId, String shareLink, List<String> mediaUrls, List<String> mediaTypes,
                        String thumbnailUrl, List<PostMediaDto> media, long reactionCount, long commentCount, long viewCount,
                        long saveCount, long shareCount, boolean likedByMe, boolean savedByMe, Instant createdAt, Instant updatedAt,
                        Instant savedAt, String savedCollectionName, Integer topicId,
                        ak.dev.nibras.app.knowledge.topics.TopicRef topic, PostLayoutDto layout) {
        this(id, authorId, author, postType, status, visibility, textContent, audioTrackUrl, audioTrackName, locationName,
                locationLat, locationLng, sharedPostId, shareLink, mediaUrls, mediaTypes, thumbnailUrl, media, reactionCount,
                commentCount, viewCount, saveCount, shareCount, likedByMe, savedByMe, createdAt, updatedAt, savedAt,
                savedCollectionName, topicId, topic, layout, null, null, null, null);
    }
}
