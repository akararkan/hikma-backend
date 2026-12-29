package ak.dev.nibras.app.post.dto;

import java.time.Instant;
import java.util.UUID;

/** Reply with author profile inlined.
 *  Primary identifier is {@code id}; {@code parentId} points to the comment
 *  this reply hangs under. */
public record ReplyResponse(
        UUID    id,
        UUID    parentId,
        UUID    postId,
        UUID    authorId,
        AuthorSummary author,
        String  textContent,
        String  mediaUrl,
        long    reactionCount,
        boolean likedByMe,
        Boolean deleted,
        Boolean edited,
        Instant createdAt,
        // Text moderation v2: omitted from the JSON unless true
        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
        Boolean limited,
        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
        Boolean limitedNote,
        /** Edit / delete own posts: when the author last edited this reply; omitted while null. */
        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
        Instant editedAt
) {
    /** The shape before {@code editedAt}. */
    public ReplyResponse(UUID id, UUID parentId, UUID postId, UUID authorId, AuthorSummary author, String textContent, String mediaUrl,
                         long reactionCount, boolean likedByMe, Boolean deleted, Boolean edited, Instant createdAt,
                         Boolean limited, Boolean limitedNote) {
        this(id, parentId, postId, authorId, author, textContent, mediaUrl, reactionCount, likedByMe, deleted, edited, createdAt,
                limited, limitedNote, null);
    }

    public ReplyResponse withEditedAt(Instant at) {
        if (at == null) return this;
        return new ReplyResponse(id, parentId, postId, authorId, author, textContent, mediaUrl, reactionCount, likedByMe, deleted, edited,
                createdAt, limited, limitedNote, at);
    }

    /** The shape before text moderation v2: not limited. */
    public ReplyResponse(UUID id, UUID parentId, UUID postId, UUID authorId, AuthorSummary author, String textContent, String mediaUrl,
                         long reactionCount, boolean likedByMe, Boolean deleted, Boolean edited, Instant createdAt) {
        this(id, parentId, postId, authorId, author, textContent, mediaUrl, reactionCount, likedByMe, deleted, edited, createdAt, null, null);
    }

    /** The same reply marked limited ({@code limitedNote} only for its author). */
    public ReplyResponse withLimited(boolean isLimited, boolean toAuthor) {
        if (!isLimited) return this;
        return new ReplyResponse(id, parentId, postId, authorId, author, textContent, mediaUrl, reactionCount, likedByMe, deleted, edited, createdAt,
                Boolean.TRUE, toAuthor ? Boolean.TRUE : null, editedAt);
    }
}
