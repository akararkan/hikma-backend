package ak.dev.nibras.app.research.repository;

import ak.dev.nibras.app.common.jdbc.JdbcRepo;
import ak.dev.nibras.app.common.jdbc.Paging;
import org.springframework.data.jdbc.repository.query.Query;
import org.springframework.data.jdbc.repository.query.Modifying;
import ak.dev.nibras.app.research.entity.ResearchComment;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.UUID;

@Repository
public interface ResearchCommentRepository extends JdbcRepo<ResearchComment, UUID> {

    /**
     * Top-level comments for a research (parent IS NULL) — hidden comments are
     * excluded. Comment authors and their profiles are loaded for the whole
     * page in one batch each ({@code ResearchCommentHydrator}).
     *
     * <p>The moderation predicate rides alongside the {@code isHidden} one: a
     * comment the classifier held is visible to whoever wrote it and to nobody
     * else on this path (the research owner uses the sibling query). A null
     * status is a row moderation never scored and stays visible. {@code viewerId}
     * is null for anonymous readers, and {@code c.user.id = null} is never true
     * in SQL, so the author clause simply drops out.</p>
     */
    default Page<ResearchComment> findVisibleTopLevel(UUID researchId, UUID viewerId, Pageable pageable) {
        return Paging.of(pageable,
                findVisibleTopLevelRows(researchId, viewerId, Paging.limit(pageable), Paging.offset(pageable)),
                () -> countVisibleTopLevel(researchId, viewerId));
    }

    /** Top-level, live, not hidden, and either cleared by moderation or the viewer's own. */
    String VISIBLE_TOP_LEVEL = """
        FROM research_comments c
        WHERE c.research_id = :researchId
          AND c.parent_id IS NULL
          AND c.deleted_at IS NULL
          AND c.is_hidden = false
          AND (c.moderation_status IS NULL
               OR c.moderation_status = 'APPROVED'
               OR c.user_id = :viewerId)
        """;

    @Query("SELECT c.* " + VISIBLE_TOP_LEVEL + " ORDER BY c.created_at DESC LIMIT :limit OFFSET :offset")
    List<ResearchComment> findVisibleTopLevelRows(@Param("researchId") UUID researchId,
                                                  @Param("viewerId") UUID viewerId,
                                                  @Param("limit") int limit, @Param("offset") long offset);

    @Query("SELECT COUNT(*) " + VISIBLE_TOP_LEVEL)
    long countVisibleTopLevel(@Param("researchId") UUID researchId, @Param("viewerId") UUID viewerId);

    // ── Ordered reads (GET /researches/{id}/comments?sort=relevant|oldest). Same rows as the two newest-first
    //    queries, another ORDER BY. The id is the tie-breaker, so a page boundary never repeats or drops a row. ──

    /**
     * Relevance, the rule post comments use (CommentPager): days since 1970 + 1.5·ln(1 + likes + 2·replies). The same
     * for every viewer; a day of age costs as much as roughly doubling the engagement.
     */
    String RELEVANCE = """
        (EXTRACT(EPOCH FROM c.created_at) / 86400.0
         + 1.5 * LN(1 + GREATEST(COALESCE(c.like_count, 0), 0) + 2 * GREATEST(COALESCE(c.reply_count, 0), 0)))
        """;

    /** Owner view: everything live at the top level, hidden and held rows included. */
    String ALL_TOP_LEVEL = """
        FROM research_comments c
        WHERE c.research_id = :researchId
          AND c.parent_id IS NULL
          AND c.deleted_at IS NULL
        """;

    default Page<ResearchComment> findVisibleTopLevelOldest(UUID researchId, UUID viewerId, Pageable pageable) {
        return Paging.of(pageable,
                findVisibleTopLevelRowsOldest(researchId, viewerId, Paging.limit(pageable), Paging.offset(pageable)),
                () -> countVisibleTopLevel(researchId, viewerId));
    }

    default Page<ResearchComment> findVisibleTopLevelRelevant(UUID researchId, UUID viewerId, Pageable pageable) {
        return Paging.of(pageable,
                findVisibleTopLevelRowsRelevant(researchId, viewerId, Paging.limit(pageable), Paging.offset(pageable)),
                () -> countVisibleTopLevel(researchId, viewerId));
    }

    default Page<ResearchComment> findTopLevelOldest(UUID researchId, Pageable pageable) {
        return Paging.of(pageable,
                findTopLevelRowsOldest(researchId, Paging.limit(pageable), Paging.offset(pageable)),
                () -> countTopLevel(researchId));
    }

    default Page<ResearchComment> findTopLevelRelevant(UUID researchId, Pageable pageable) {
        return Paging.of(pageable,
                findTopLevelRowsRelevant(researchId, Paging.limit(pageable), Paging.offset(pageable)),
                () -> countTopLevel(researchId));
    }

    @Query("SELECT c.* " + VISIBLE_TOP_LEVEL + " ORDER BY c.created_at ASC, c.id ASC LIMIT :limit OFFSET :offset")
    List<ResearchComment> findVisibleTopLevelRowsOldest(@Param("researchId") UUID researchId,
                                                        @Param("viewerId") UUID viewerId,
                                                        @Param("limit") int limit, @Param("offset") long offset);

    @Query("SELECT c.* " + VISIBLE_TOP_LEVEL + " ORDER BY " + RELEVANCE
            + " DESC, c.created_at DESC, c.id DESC LIMIT :limit OFFSET :offset")
    List<ResearchComment> findVisibleTopLevelRowsRelevant(@Param("researchId") UUID researchId,
                                                          @Param("viewerId") UUID viewerId,
                                                          @Param("limit") int limit, @Param("offset") long offset);

    @Query("SELECT c.* " + ALL_TOP_LEVEL + " ORDER BY c.created_at ASC, c.id ASC LIMIT :limit OFFSET :offset")
    List<ResearchComment> findTopLevelRowsOldest(@Param("researchId") UUID researchId,
                                                 @Param("limit") int limit, @Param("offset") long offset);

    @Query("SELECT c.* " + ALL_TOP_LEVEL + " ORDER BY " + RELEVANCE
            + " DESC, c.created_at DESC, c.id DESC LIMIT :limit OFFSET :offset")
    List<ResearchComment> findTopLevelRowsRelevant(@Param("researchId") UUID researchId,
                                                   @Param("limit") int limit, @Param("offset") long offset);

    /**
     * Top-level comments for a research (parent IS NULL) — the research owner's
     * view, so it includes both hidden and moderation-held rows. The owner is
     * the one person who needs to see everything attached to their paper.
     */
    default Page<ResearchComment> findByResearchIdAndParentIsNullAndDeletedAtIsNullOrderByCreatedAtDesc(
            UUID researchId, Pageable pageable) {
        return Paging.of(pageable,
                findTopLevelRows(researchId, Paging.limit(pageable), Paging.offset(pageable)),
                () -> countTopLevel(researchId));
    }

    @Query("""
        SELECT * FROM research_comments
        WHERE research_id = :researchId
          AND parent_id IS NULL
          AND deleted_at IS NULL
        ORDER BY created_at DESC
        LIMIT :limit OFFSET :offset
        """)
    List<ResearchComment> findTopLevelRows(@Param("researchId") UUID researchId,
                                           @Param("limit") int limit, @Param("offset") long offset);

    @Query("SELECT COUNT(*) FROM research_comments WHERE research_id = :researchId AND parent_id IS NULL AND deleted_at IS NULL")
    long countTopLevel(@Param("researchId") UUID researchId);

    // ── Comment likes (junction table managed via native queries) ─────────────

    @Query(value = """
        SELECT EXISTS (
            SELECT 1 FROM research_comment_likes
            WHERE comment_id = :commentId AND user_id = :userId
        )
    """)
    boolean existsLikeByCommentIdAndUserId(@Param("commentId") UUID commentId,
                                           @Param("userId") UUID userId);

    @Modifying
    @Query(value = """
        INSERT INTO research_comment_likes (comment_id, user_id, created_at)
        VALUES (:commentId, :userId, NOW())
        ON CONFLICT DO NOTHING
    """)
    void insertCommentLike(@Param("commentId") UUID commentId, @Param("userId") UUID userId);

    @Modifying
    @Query(value = """
        DELETE FROM research_comment_likes
        WHERE comment_id = :commentId AND user_id = :userId
    """)
    void deleteCommentLike(@Param("commentId") UUID commentId, @Param("userId") UUID userId);

    /**
     * Drop every like on a comment in one statement — used when a comment is
     * soft-deleted so the join table doesn't leak rows pointing at a hidden
     * comment. Mirrors {@code PostCommentReactionRepository.deleteAllByCommentId}.
     */
    @Modifying
    @Query(value = """
        DELETE FROM research_comment_likes
        WHERE comment_id = :commentId
    """)
    void deleteAllLikesByCommentId(@Param("commentId") UUID commentId);

    /**
     * Cascade purge of the like rows for an entire research thread. The FK
     * {@code research_comment_likes.comment_id → research_comments(id)} is
     * NO ACTION, so the likes must go first or the
     * comment purge fails with a constraint violation.
     */
    @Modifying
    @Query(value = """
        DELETE FROM research_comment_likes
        WHERE comment_id IN (SELECT id FROM research_comments WHERE research_id = :researchId)
    """)
    int deleteAllLikesByResearchId(@Param("researchId") UUID researchId);

    /**
     * Atomic clamp-at-zero increment/decrement of the denormalised
     * {@code likeCount}. Mirrors {@code PostCommentRepository.updateReactionCount}
     * — using entity setter + save was racy and would silently lose updates
     * under concurrent reactions, causing the counter to drift below the
     * actual reaction-row count.
     */
    @Modifying
    @Query("UPDATE research_comments SET like_count = GREATEST(like_count + :delta, 0) WHERE id = :id")
    void updateLikeCount(@Param("id") UUID id, @Param("delta") long delta);

    /**
     * Atomic clamp-at-zero increment/decrement of the denormalised
     * {@code replyCount}. Same rationale as {@link #updateLikeCount}.
     */
    @Modifying
    @Query("UPDATE research_comments SET reply_count = GREATEST(reply_count + :delta, 0) WHERE id = :id")
    void updateReplyCount(@Param("id") UUID id, @Param("delta") long delta);

    // ── Reconciliation queries (used by CounterReconciler to rebuild counters
    //    from the source-of-truth row counts, not from the possibly-drifted
    //    denormalised columns) ─────────────────────────────────────────────

    @Query(value = """
        SELECT COUNT(*) FROM research_comment_likes WHERE comment_id = :commentId
    """)
    long countLikesByCommentId(@Param("commentId") UUID commentId);

    @Query("SELECT COUNT(*) FROM research_comments WHERE parent_id = :parentId AND deleted_at IS NULL")
    long countLiveRepliesByParentId(@Param("parentId") UUID parentId);

    /** Live (non-deleted) comments on a research. Used to rebuild {@code research.commentCount}. */
    @Query("SELECT COUNT(*) FROM research_comments WHERE research_id = :researchId AND deleted_at IS NULL")
    long countLiveByResearchId(@Param("researchId") UUID researchId);

    /** Used by the dedup window to recover the original write on a duplicate submission. */
    @Query("""
           SELECT * FROM research_comments
           WHERE research_id = :researchId
             AND user_id     = :userId
             AND content     = :content
             AND deleted_at  IS NULL
           ORDER BY created_at DESC
           """)
    List<ResearchComment> findRecentByAuthorAndContent(@Param("researchId") UUID researchId,
                                                       @Param("userId") UUID userId,
                                                       @Param("content") String content);

    // ── Bulk reconcile from source-of-truth row counts ──────────────────────

    @Modifying
    @Query(value = """
        UPDATE research_comments SET like_count = (
            SELECT COUNT(*) FROM research_comment_likes l WHERE l.comment_id = research_comments.id
        )
        """)
    int bulkReconcileLikeCount();

    @Modifying
    @Query(value = """
        UPDATE research_comments parent SET reply_count = (
            SELECT COUNT(*) FROM research_comments c
            WHERE c.parent_id = parent.id AND c.deleted_at IS NULL
        )
        """)
    int bulkReconcileReplyCount();

    /**
     * Cascade purge — used when the parent research is hard-deleted. Comments
     * include nested replies under the same {@code research_id}, so a single
     * statement clears the whole thread tree. The companion
     * {@code research_comment_likes} rows are removed by ON DELETE CASCADE.
     */
    @Modifying
    @Query("DELETE FROM research_comments WHERE research_id = :researchId")
    int deleteAllByResearchId(@Param("researchId") UUID researchId);

    @Query("SELECT id FROM research_comments WHERE research_id = :researchId")
    List<UUID> findIdsByResearchId(@Param("researchId") UUID researchId);

    /**
     * Replies of the given comments, oldest first — the rows only ({@code @Unhydrated}):
     * {@code ResearchCommentHydrator} calls this and completes parents and replies together.
     */
    @ak.dev.nibras.app.common.jdbc.hydration.Unhydrated
    @Query("SELECT * FROM research_comments WHERE parent_id = ANY(:parentIds) ORDER BY created_at ASC")
    List<ResearchComment> findRepliesOf(@Param("parentIds") UUID[] parentIds);

    /** Soft-deletes the given replies — a deleted top-level comment takes its thread with it. */
    @Modifying
    @Query("UPDATE research_comments SET deleted_at = :at, like_count = 0 WHERE id = ANY(:ids) AND deleted_at IS NULL")
    int softDeleteReplies(@Param("ids") UUID[] ids, @Param("at") java.time.LocalDateTime at);
}
