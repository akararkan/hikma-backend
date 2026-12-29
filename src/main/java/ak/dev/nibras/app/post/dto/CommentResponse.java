package ak.dev.nibras.app.post.dto;

import java.time.Instant;
import java.util.UUID;

/** Comment with author profile inlined — no client-side hydration needed.
 *  The primary identifier is named {@code id} (matching {@code PostResponse}
 *  and the standard {@code entity.id} JS convention). */
public record CommentResponse(
        UUID    id,
        UUID    postId,
        UUID    authorId,
        AuthorSummary author,
        String  textContent,
        String  mediaUrl,
        String  mediaType,
        // ── Live counters from comment_counters ────────────────────────
        long    reactionCount,
        long    replyCount,
        boolean likedByMe,
        Boolean deleted,
        Boolean edited,
        Instant createdAt,
        // Text moderation v2: omitted from the JSON unless true
        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
        Boolean limited,
        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
        Boolean limitedNote,
        /** Edit / delete own posts: when the author last edited this comment (the "Edited" label); omitted while null. */
        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
        Instant editedAt
) {
    /** The shape before {@code editedAt}. */
    public CommentResponse(UUID id, UUID postId, UUID authorId, AuthorSummary author, String textContent, String mediaUrl, String mediaType,
                           long reactionCount, long replyCount, boolean likedByMe, Boolean deleted, Boolean edited, Instant createdAt,
                           Boolean limited, Boolean limitedNote) {
        this(id, postId, authorId, author, textContent, mediaUrl, mediaType, reactionCount, replyCount, likedByMe, deleted, edited, createdAt,
                limited, limitedNote, null);
    }

    public CommentResponse withEditedAt(Instant at) {
        if (at == null) return this;
        return new CommentResponse(id, postId, authorId, author, textContent, mediaUrl, mediaType, reactionCount, replyCount, likedByMe, deleted, edited,
                createdAt, limited, limitedNote, at);
    }

    /** The shape before text moderation v2: not limited. */
    public CommentResponse(UUID id, UUID postId, UUID authorId, AuthorSummary author, String textContent, String mediaUrl, String mediaType,
                           long reactionCount, long replyCount, boolean likedByMe, Boolean deleted, Boolean edited, Instant createdAt) {
        this(id, postId, authorId, author, textContent, mediaUrl, mediaType, reactionCount, replyCount, likedByMe, deleted, edited, createdAt, null, null);
    }

    /** The same comment marked limited ({@code limitedNote} only for its author). */
    public CommentResponse withLimited(boolean isLimited, boolean toAuthor) {
        if (!isLimited) return this;
        return new CommentResponse(id, postId, authorId, author, textContent, mediaUrl, mediaType, reactionCount, replyCount, likedByMe, deleted, edited,
                createdAt, Boolean.TRUE, toAuthor ? Boolean.TRUE : null, editedAt);
    }
}
