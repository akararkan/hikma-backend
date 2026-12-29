package ak.dev.nibras.app.post.dto;

import java.time.Instant;
import java.util.UUID;

/**
 * Read model for one entry in a profile / home feed / reels list.
 * Carries the author summary inline so the UI never shows
 * "unknown user". Primary identifier is {@code id} to match
 * {@code PostResponse} and the {@code entity.id} JS convention.
 *
 * <p><b>{@code entityType}</b> is the top-level discriminator —
 * {@code POST | RESEARCH | QUESTION}. The frontend reads
 * it FIRST and dispatches to the right detail endpoint
 * ({@code /api/v1/posts/{id}}, {@code /api/v1/researches/{id}},
 * {@code /api/v1/questions/{id}}).
 * {@code postType} is a sub-flavour inside POST (POST / REEL / SHARE)
 * and is ignored for non-POST entries — for RESEARCH/QUESTION it carries
 * a label like "PUBLICATION" or "QUESTION" purely for UI badge convenience.</p>
 *
 * <p>Counter fields (reactionCount … shareCount) are zero for
 * RESEARCH / QUESTION entries — their counters are NOT bulk-hydrated at
 * feed read time (would create cross-domain coupling); the frontend pulls
 * them from the entity's own detail endpoint on click-through.</p>
 *
 * <p><b>Ranking fields</b> (nullable — populated only by the ranked home
 * feed): {@code source} says why the item is here
 * ({@code FOLLOWING | SELF | EXPLORE}) so the UI can label
 * "Suggested for you"; {@code rankScore} is the final
 * ranking score (debug/telemetry — ordering is already applied).</p>
 */
public record FeedItemResponse(
        UUID    id,
        UUID    authorId,
        AuthorSummary author,
        String  entityType,
        String  postType,
        String  textPreview,
        String  mediaUrl,
        String  videoUrl,   // REEL only — first VIDEO-type URL from posts_by_id; null for all other types
        // ── Live counters from post_counters (POST entries only; 0 for research/qna) ──
        long    reactionCount,
        long    commentCount,
        long    viewCount,
        long    saveCount,
        long    shareCount,
        boolean likedByMe,
        boolean savedByMe,
        Instant createdAt,
        // ── Ranked-feed additions (null on non-ranked paths — additive, mapper-safe) ──
        String  source,
        Double  rankScore,
        // ── Adaptive playback (null until the HLS packager has run — additive) ──
        String  videoHlsUrl,   // REEL only — CMAF/fMP4 HLS master; videoUrl stays progressive MP4
        // ── Create flow (docs/create/CREATE_FLOW.md sections 6.1 and 7.1); all null/absent on RESEARCH/QUESTION rows and on posts
        //    created before the feature — additive, clients keep the old behaviour when they are null ─────────────────────────
        /** How the media is framed ({@code mode}, {@code frameMode}, {@code frameRatio}); null for posts without a layout. */
        PostLayoutDto layout,
        /** Per-item shape and the author's display choices (width, height, aspectRatio, fitMode, focal, placeholders, alt text). */
        java.util.List<PostMediaDto> media,
        /** The creator turned comments off; existing comments stay readable, new ones are refused with COMMENTS_DISABLED. */
        Boolean commentsOff,
        /** The like count is hidden from everyone but the author (the count above is then 0; likes still work). */
        Boolean likeCountHidden,
        /** The creator allows downloads of this post's video. */
        Boolean allowDownload,
        // ── Edit / delete own posts (docs/post-actions/DESIGN.md): additive; omitted from the JSON while null ──────────
        /** When the author last changed the words, place or media set; null = never edited. */
        Instant editedAt,
        /** Bumped by every edit / delete / restore: the {@code If-Match} value of an edit. */
        Long version,
        /** True for the author only (the server still checks on every call). */
        Boolean canEdit
) {

    /** The shape before the edit fields (24 components): none of them set. */
    public FeedItemResponse(UUID id, UUID authorId, AuthorSummary author,
                            String entityType, String postType,
                            String textPreview, String mediaUrl, String videoUrl,
                            long reactionCount, long commentCount, long viewCount,
                            long saveCount, long shareCount,
                            boolean likedByMe, boolean savedByMe, Instant createdAt,
                            String source, Double rankScore, String videoHlsUrl,
                            PostLayoutDto layout, java.util.List<PostMediaDto> media,
                            Boolean commentsOff, Boolean likeCountHidden, Boolean allowDownload) {
        this(id, authorId, author, entityType, postType, textPreview, mediaUrl, videoUrl,
             reactionCount, commentCount, viewCount, saveCount, shareCount,
             likedByMe, savedByMe, createdAt, source, rankScore, videoHlsUrl,
             layout, media, commentsOff, likeCountHidden, allowDownload, null, null, null);
    }

    /** Copy with the edit fields attached; {@code canEdit} is sent only when true. */
    public FeedItemResponse withActions(Instant editedAt, Long version, boolean canEdit) {
        return new FeedItemResponse(id, authorId, author, entityType, postType,
                textPreview, mediaUrl, videoUrl,
                reactionCount, commentCount, viewCount, saveCount, shareCount,
                likedByMe, savedByMe, createdAt,
                source, rankScore, videoHlsUrl, layout, media, commentsOff, likeCountHidden, allowDownload,
                editedAt, version, canEdit ? Boolean.TRUE : null);
    }

    /**
     * Legacy-shape constructor — every pre-ranking construction site
     * (hydrator, profile feed, reels) builds through this and gets null
     * ranking fields. Keeps the record additive for JSON consumers.
     */
    public FeedItemResponse(UUID id, UUID authorId, AuthorSummary author,
                            String entityType, String postType,
                            String textPreview, String mediaUrl, String videoUrl,
                            long reactionCount, long commentCount, long viewCount,
                            long saveCount, long shareCount,
                            boolean likedByMe, boolean savedByMe, Instant createdAt) {
        this(id, authorId, author, entityType, postType, textPreview, mediaUrl, videoUrl,
             reactionCount, commentCount, viewCount, saveCount, shareCount,
             likedByMe, savedByMe, createdAt,
             null, null, null);
    }

    /** The shape before the create flow (19 components). Keeps every older construction site source-compatible. */
    public FeedItemResponse(UUID id, UUID authorId, AuthorSummary author,
                            String entityType, String postType,
                            String textPreview, String mediaUrl, String videoUrl,
                            long reactionCount, long commentCount, long viewCount,
                            long saveCount, long shareCount,
                            boolean likedByMe, boolean savedByMe, Instant createdAt,
                            String source, Double rankScore, String videoHlsUrl) {
        this(id, authorId, author, entityType, postType, textPreview, mediaUrl, videoUrl,
             reactionCount, commentCount, viewCount, saveCount, shareCount,
             likedByMe, savedByMe, createdAt, source, rankScore, videoHlsUrl,
             null, null, null, null, null);
    }

    /** Copy with ranking metadata attached (records are immutable). */
    public FeedItemResponse withRanking(String source, double rankScore) {
        return new FeedItemResponse(id, authorId, author, entityType, postType,
                textPreview, mediaUrl, videoUrl,
                reactionCount, commentCount, viewCount, saveCount, shareCount,
                likedByMe, savedByMe, createdAt,
                source, rankScore, videoHlsUrl, layout, media, commentsOff, likeCountHidden, allowDownload, editedAt, version, canEdit);
    }

    /** Copy with the adaptive playback URL attached (null-safe no-op). */
    public FeedItemResponse withVideoHls(String hlsUrl) {
        if (hlsUrl == null) return this;
        return new FeedItemResponse(id, authorId, author, entityType, postType,
                textPreview, mediaUrl, videoUrl,
                reactionCount, commentCount, viewCount, saveCount, shareCount,
                likedByMe, savedByMe, createdAt,
                source, rankScore, hlsUrl, layout, media, commentsOff, likeCountHidden, allowDownload, editedAt, version, canEdit);
    }

    /** Copy with the create-flow layout, per-item media fields and the creator's settings attached. */
    public FeedItemResponse withExtras(PostLayoutDto layout, java.util.List<PostMediaDto> media,
                                       boolean commentsOff, boolean likeCountHidden, boolean allowDownload) {
        return new FeedItemResponse(id, authorId, author, entityType, postType,
                textPreview, mediaUrl, videoUrl,
                reactionCount, commentCount, viewCount, saveCount, shareCount,
                likedByMe, savedByMe, createdAt,
                source, rankScore, videoHlsUrl, layout, media, commentsOff, likeCountHidden, allowDownload, editedAt, version, canEdit);
    }

    /** Copy for a viewer who may not see the like count: the count is 0 and {@code likeCountHidden} says why. */
    public FeedItemResponse withLikeCountHidden() {
        return new FeedItemResponse(id, authorId, author, entityType, postType,
                textPreview, mediaUrl, videoUrl,
                0L, commentCount, viewCount, saveCount, shareCount,
                likedByMe, savedByMe, createdAt,
                source, rankScore, videoHlsUrl, layout, media, commentsOff, Boolean.TRUE, allowDownload, editedAt, version, canEdit);
    }
}
