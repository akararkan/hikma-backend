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
        ak.dev.nibras.app.common.security.ContentAccessPolicy.Capabilities capabilities,
        // Text moderation v2 (docs/moderation/PHASE3_BACKEND.md): omitted from the JSON unless true, so older clients never see a new field by default
        /** The caption was limited: shown as usual, kept out of previews, search and guests. */
        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
        Boolean limited,
        /** Author only: readers get a folded version. */
        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
        Boolean limitedNote,
        // Edit / delete own posts (docs/post-actions/DESIGN.md): additive, omitted from the JSON while null
        /** When the author last changed the words, place or media set; null = never edited. */
        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
        Instant editedAt,
        /** Bumped by every edit, delete and restore; send it back as {@code If-Match: "<version>"} to detect a change made elsewhere. */
        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
        Long version,
        /** True for the author only (the server still checks on every call). */
        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
        Boolean canEdit,
        /** A saved or shared post that was deleted: only {@code id}, {@code postType}, {@code savedAt} and this flag are sent. */
        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
        Boolean unavailable
) {
    /** The shape before {@code unavailable}. */
    public PostResponse(UUID id, UUID authorId, AuthorSummary author, String postType, String status, String visibility,
                        String textContent, String audioTrackUrl, String audioTrackName, String locationName, Double locationLat,
                        Double locationLng, UUID sharedPostId, String shareLink, List<String> mediaUrls, List<String> mediaTypes,
                        String thumbnailUrl, List<PostMediaDto> media, long reactionCount, long commentCount, long viewCount,
                        long saveCount, long shareCount, boolean likedByMe, boolean savedByMe, Instant createdAt, Instant updatedAt,
                        Instant savedAt, String savedCollectionName, Integer topicId,
                        ak.dev.nibras.app.knowledge.topics.TopicRef topic, PostLayoutDto layout, Boolean commentsOff,
                        Boolean likeCountHidden, Boolean allowDownload,
                        ak.dev.nibras.app.common.security.ContentAccessPolicy.Capabilities capabilities,
                        Boolean limited, Boolean limitedNote, Instant editedAt, Long version, Boolean canEdit) {
        this(id, authorId, author, postType, status, visibility, textContent, audioTrackUrl, audioTrackName, locationName,
                locationLat, locationLng, sharedPostId, shareLink, mediaUrls, mediaTypes, thumbnailUrl, media, reactionCount,
                commentCount, viewCount, saveCount, shareCount, likedByMe, savedByMe, createdAt, updatedAt, savedAt,
                savedCollectionName, topicId, topic, layout, commentsOff, likeCountHidden, allowDownload, capabilities,
                limited, limitedNote, editedAt, version, canEdit, null);
    }

    /**
     * The card of a post that was deleted: what a saved list or a shared post shows instead of it (id and type only, never text,
     * media or author). Clients render "This post is no longer available".
     */
    public static PostResponse unavailable(UUID id, String postType, Instant savedAt) {
        return new PostResponse(id, null, null, postType, null, null, null, null, null, null, null, null, null, null, null, null,
                null, null, 0, 0, 0, 0, 0, false, false, null, null, savedAt, null, null, null, null, null, null, null, null,
                null, null, null, null, null, Boolean.TRUE);
    }

    /** The shape before the edit fields: no editedAt / version / canEdit. */
    public PostResponse(UUID id, UUID authorId, AuthorSummary author, String postType, String status, String visibility,
                        String textContent, String audioTrackUrl, String audioTrackName, String locationName, Double locationLat,
                        Double locationLng, UUID sharedPostId, String shareLink, List<String> mediaUrls, List<String> mediaTypes,
                        String thumbnailUrl, List<PostMediaDto> media, long reactionCount, long commentCount, long viewCount,
                        long saveCount, long shareCount, boolean likedByMe, boolean savedByMe, Instant createdAt, Instant updatedAt,
                        Instant savedAt, String savedCollectionName, Integer topicId,
                        ak.dev.nibras.app.knowledge.topics.TopicRef topic, PostLayoutDto layout, Boolean commentsOff,
                        Boolean likeCountHidden, Boolean allowDownload,
                        ak.dev.nibras.app.common.security.ContentAccessPolicy.Capabilities capabilities,
                        Boolean limited, Boolean limitedNote) {
        this(id, authorId, author, postType, status, visibility, textContent, audioTrackUrl, audioTrackName, locationName,
                locationLat, locationLng, sharedPostId, shareLink, mediaUrls, mediaTypes, thumbnailUrl, media, reactionCount,
                commentCount, viewCount, saveCount, shareCount, likedByMe, savedByMe, createdAt, updatedAt, savedAt,
                savedCollectionName, topicId, topic, layout, commentsOff, likeCountHidden, allowDownload, capabilities,
                limited, limitedNote, null, null, null);
    }

    /** The same post with the edit fields filled in (no-op when there is nothing to add). {@code canEdit} is sent only when true. */
    public PostResponse withActions(Instant editedAt, Long version, boolean canEdit) {
        return new PostResponse(id, authorId, author, postType, status, visibility, textContent, audioTrackUrl, audioTrackName, locationName,
                locationLat, locationLng, sharedPostId, shareLink, mediaUrls, mediaTypes, thumbnailUrl, media, reactionCount,
                commentCount, viewCount, saveCount, shareCount, likedByMe, savedByMe, createdAt, updatedAt, savedAt,
                savedCollectionName, topicId, topic, layout, commentsOff, likeCountHidden, allowDownload, capabilities,
                limited, limitedNote, editedAt, version, canEdit ? Boolean.TRUE : null);
    }

    /** The shape before text moderation v2 (capabilities last): not limited. */
    public PostResponse(UUID id, UUID authorId, AuthorSummary author, String postType, String status, String visibility,
                        String textContent, String audioTrackUrl, String audioTrackName, String locationName, Double locationLat,
                        Double locationLng, UUID sharedPostId, String shareLink, List<String> mediaUrls, List<String> mediaTypes,
                        String thumbnailUrl, List<PostMediaDto> media, long reactionCount, long commentCount, long viewCount,
                        long saveCount, long shareCount, boolean likedByMe, boolean savedByMe, Instant createdAt, Instant updatedAt,
                        Instant savedAt, String savedCollectionName, Integer topicId,
                        ak.dev.nibras.app.knowledge.topics.TopicRef topic, PostLayoutDto layout, Boolean commentsOff,
                        Boolean likeCountHidden, Boolean allowDownload,
                        ak.dev.nibras.app.common.security.ContentAccessPolicy.Capabilities capabilities) {
        this(id, authorId, author, postType, status, visibility, textContent, audioTrackUrl, audioTrackName, locationName,
                locationLat, locationLng, sharedPostId, shareLink, mediaUrls, mediaTypes, thumbnailUrl, media, reactionCount,
                commentCount, viewCount, saveCount, shareCount, likedByMe, savedByMe, createdAt, updatedAt, savedAt,
                savedCollectionName, topicId, topic, layout, commentsOff, likeCountHidden, allowDownload, capabilities, null, null);
    }

    /** The same post marked limited ({@code limitedNote} only for its author). Not limited: this object. */
    public PostResponse withLimited(boolean isLimited, boolean toAuthor) {
        if (!isLimited) return this;
        return new PostResponse(id, authorId, author, postType, status, visibility, textContent, audioTrackUrl, audioTrackName, locationName,
                locationLat, locationLng, sharedPostId, shareLink, mediaUrls, mediaTypes, thumbnailUrl, media, reactionCount,
                commentCount, viewCount, saveCount, shareCount, likedByMe, savedByMe, createdAt, updatedAt, savedAt,
                savedCollectionName, topicId, topic, layout, commentsOff, likeCountHidden, allowDownload, capabilities, Boolean.TRUE, toAuthor ? Boolean.TRUE : null,
                editedAt, version, canEdit);
    }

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
