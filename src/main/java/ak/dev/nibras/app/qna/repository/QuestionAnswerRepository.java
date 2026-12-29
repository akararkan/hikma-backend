package ak.dev.nibras.app.qna.repository;

import ak.dev.nibras.app.common.jdbc.JdbcRepo;
import ak.dev.nibras.app.common.jdbc.Paging;
import ak.dev.nibras.app.common.jdbc.Sql;
import ak.dev.nibras.app.common.jdbc.ObjectArrayRowMapper;
import org.springframework.data.jdbc.repository.query.Query;
import org.springframework.data.jdbc.repository.query.Modifying;
import ak.dev.nibras.app.qna.entity.QuestionAnswer;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
public interface QuestionAnswerRepository extends JdbcRepo<QuestionAnswer, UUID> {

    Page<QuestionAnswer> findByQuestionIdAndDeletedAtIsNullOrderByCreatedAtAsc(UUID questionId, Pageable pageable);

    /**
     * Every answer the {@code irc-answers} index may legitimately hold. There is
     * one document per answer and no viewer to grant an author carve-out to, so
     * held and rejected rows are excluded outright; the null case is the
     * pre-pipeline archive, which stays indexed.
     */
    default Page<QuestionAnswer> findIndexable(Pageable pageable) {
        return Paging.of(pageable,
                findIndexableRows(Paging.limit(pageable), Paging.offset(pageable)),
                this::countIndexable);
    }

    @Query("""
        SELECT a.* FROM question_answers a
        WHERE a.deleted_at IS NULL
          AND (a.moderation_status IS NULL OR a.moderation_status = 'APPROVED')
        ORDER BY a.created_at, a.id
        LIMIT :limit OFFSET :offset
        """)
    List<QuestionAnswer> findIndexableRows(@Param("limit") int limit, @Param("offset") long offset);

    @Query("""
        SELECT COUNT(*) FROM question_answers a
        WHERE a.deleted_at IS NULL
          AND (a.moderation_status IS NULL OR a.moderation_status = 'APPROVED')
        """)
    long countIndexable();

    /** Used by the dedup window to recover the original write on a duplicate submission. */
    @Query("""
           SELECT * FROM question_answers
           WHERE question_id = :questionId
             AND author_id   = :authorId
             AND body        = :body
             AND deleted_at  IS NULL
           ORDER BY created_at DESC
           """)
    List<QuestionAnswer> findRecentByAuthorAndBody(@Param("questionId") UUID questionId,
                                                   @Param("authorId") UUID authorId,
                                                   @Param("body") String body);

    /** Top-level answers only (no reanswers). */
    default Page<QuestionAnswer> findByQuestionIdAndParentAnswerIsNullAndDeletedAtIsNullOrderByCreatedAtAsc(
            UUID questionId, Pageable pageable) {
        return findByQuestionIdAndParentAnswerIdIsNullAndDeletedAtIsNullOrderByCreatedAtAsc(questionId, pageable);
    }

    Page<QuestionAnswer> findByQuestionIdAndParentAnswerIdIsNullAndDeletedAtIsNullOrderByCreatedAtAsc(
            UUID questionId, Pageable pageable);

    /** Reanswers (replies) under a given parent answer. */
    Page<QuestionAnswer> findByParentAnswerIdAndDeletedAtIsNullOrderByCreatedAtAsc(
            UUID parentAnswerId, Pageable pageable);

    long countByParentAnswerIdAndDeletedAtIsNull(UUID parentAnswerId);

    Optional<QuestionAnswer> findByIdAndQuestionIdAndDeletedAtIsNull(UUID answerId, UUID questionId);

    Optional<QuestionAnswer> findByIdAndDeletedAtIsNull(UUID answerId);

    /**
     * Restriction-aware top-level answer listing — answers authored by users
     * the question author has restricted are hidden from everyone except the
     * question author and the answer author themselves.
     *
     * <p>{@code requesterId} may be null for anonymous viewers; the existence
     * sub-query then enforces full restriction.</p>
     */
    /**
     * Restriction- AND block-aware top-level answer listing.
     * - Restriction (asymmetric, set by question author) hides restricted authors.
     * - Block (symmetric, between viewer and answer author) hides each from the other.
     * The viewer always sees their own answers and the question author always
     * sees every answer, regardless of restriction. Block is enforced even on
     * the question author when the answer author has them in a block edge.
     *
     * <p>Moderation (docs/moderation/) rides on the same clause but with a
     * <b>narrower</b> carve-out than restriction: only the answer's own author
     * sees it while it is held. The question author is explicitly not included —
     * restriction is their own decision about someone else's answer, whereas a
     * held answer has not cleared the platform's checks for anyone yet.</p>
     */
    default Page<QuestionAnswer> findVisibleTopLevelAnswers(UUID questionId, UUID requesterId,
                                                            List<UUID> blockedIds, Pageable pageable) {
        UUID[] blocked = Sql.uuids(blockedIds);
        return Paging.of(pageable,
                findVisibleTopLevelAnswerRows(questionId, requesterId, blocked,
                        Paging.limit(pageable), Paging.offset(pageable)),
                () -> countVisibleTopLevelAnswers(questionId, requesterId, blocked));
    }

    /**
     * Top-level answers a reader may see: live, not from a blocked author, cleared
     * by moderation (or the reader's own), and not from someone the question's
     * author restricted — unless the reader is that author or the answer's author.
     * A NULL requester simply matches none of the "own" arms.
     */
    String VISIBLE_TOP_LEVEL = """
        FROM question_answers a
        JOIN questions q ON q.id = a.question_id
        WHERE a.question_id = :questionId
          AND a.parent_answer_id IS NULL
          AND a.deleted_at IS NULL
          AND a.author_id <> ALL(:blockedIds)
          AND (a.moderation_status IS NULL
               OR a.moderation_status = 'APPROVED'
               OR a.author_id = :requesterId)
          AND (q.author_id = :requesterId
               OR a.author_id = :requesterId
               OR NOT EXISTS (
                   SELECT 1 FROM user_restrictions r
                   WHERE r.restrictor_id = q.author_id
                     AND r.restricted_id = a.author_id))
        """;

    /** Sorted pages (QNA_V2 §2): {@code top} = most helpful first (reactions, then oldest), {@code newest}. */
    default Page<QuestionAnswer> findVisibleTopLevelAnswers(UUID questionId, UUID requesterId,
                                                            List<UUID> blockedIds, Pageable pageable, String sort) {
        UUID[] blocked = Sql.uuids(blockedIds);
        String s = sort == null ? "top" : sort.trim().toLowerCase(java.util.Locale.ROOT);
        List<QuestionAnswer> rows = switch (s) {
            case "newest" -> findVisibleTopLevelAnswerRowsNewest(questionId, requesterId, blocked,
                    Paging.limit(pageable), Paging.offset(pageable));
            case "oldest" -> findVisibleTopLevelAnswerRows(questionId, requesterId, blocked,
                    Paging.limit(pageable), Paging.offset(pageable));
            default -> findVisibleTopLevelAnswerRowsTop(questionId, requesterId, blocked,
                    Paging.limit(pageable), Paging.offset(pageable));
        };
        return Paging.of(pageable, rows, () -> countVisibleTopLevelAnswers(questionId, requesterId, blocked));
    }

    @Query("SELECT a.* " + VISIBLE_TOP_LEVEL + " ORDER BY a.reaction_count DESC, a.created_at ASC LIMIT :limit OFFSET :offset")
    List<QuestionAnswer> findVisibleTopLevelAnswerRowsTop(@Param("questionId") UUID questionId,
                                                          @Param("requesterId") UUID requesterId,
                                                          @Param("blockedIds") UUID[] blockedIds,
                                                          @Param("limit") int limit, @Param("offset") long offset);

    @Query("SELECT a.* " + VISIBLE_TOP_LEVEL + " ORDER BY a.created_at DESC LIMIT :limit OFFSET :offset")
    List<QuestionAnswer> findVisibleTopLevelAnswerRowsNewest(@Param("questionId") UUID questionId,
                                                             @Param("requesterId") UUID requesterId,
                                                             @Param("blockedIds") UUID[] blockedIds,
                                                             @Param("limit") int limit, @Param("offset") long offset);

    @Query("SELECT a.* " + VISIBLE_TOP_LEVEL + " ORDER BY a.created_at ASC LIMIT :limit OFFSET :offset")
    List<QuestionAnswer> findVisibleTopLevelAnswerRows(@Param("questionId") UUID questionId,
                                                       @Param("requesterId") UUID requesterId,
                                                       @Param("blockedIds") UUID[] blockedIds,
                                                       @Param("limit") int limit, @Param("offset") long offset);

    @Query("SELECT COUNT(*) " + VISIBLE_TOP_LEVEL)
    long countVisibleTopLevelAnswers(@Param("questionId") UUID questionId,
                                     @Param("requesterId") UUID requesterId,
                                     @Param("blockedIds") UUID[] blockedIds);

    default Page<QuestionAnswer> findVisibleReanswers(UUID parentAnswerId, UUID requesterId,
                                                      List<UUID> blockedIds, Pageable pageable) {
        UUID[] blocked = Sql.uuids(blockedIds);
        return Paging.of(pageable,
                findVisibleReanswerRows(parentAnswerId, requesterId, blocked,
                        Paging.limit(pageable), Paging.offset(pageable)),
                () -> countVisibleReanswers(parentAnswerId, requesterId, blocked));
    }

    /** Reanswers under one answer, with the same visibility rules as {@link #VISIBLE_TOP_LEVEL}. */
    String VISIBLE_REANSWERS = """
        FROM question_answers a
        JOIN questions q ON q.id = a.question_id
        WHERE a.parent_answer_id = :parentAnswerId
          AND a.deleted_at IS NULL
          AND a.author_id <> ALL(:blockedIds)
          AND (a.moderation_status IS NULL
               OR a.moderation_status = 'APPROVED'
               OR a.author_id = :requesterId)
          AND (q.author_id = :requesterId
               OR a.author_id = :requesterId
               OR NOT EXISTS (
                   SELECT 1 FROM user_restrictions r
                   WHERE r.restrictor_id = q.author_id
                     AND r.restricted_id = a.author_id))
        """;

    @Query("SELECT a.* " + VISIBLE_REANSWERS + " ORDER BY a.created_at ASC LIMIT :limit OFFSET :offset")
    List<QuestionAnswer> findVisibleReanswerRows(@Param("parentAnswerId") UUID parentAnswerId,
                                                 @Param("requesterId") UUID requesterId,
                                                 @Param("blockedIds") UUID[] blockedIds,
                                                 @Param("limit") int limit, @Param("offset") long offset);

    @Query("SELECT COUNT(*) " + VISIBLE_REANSWERS)
    long countVisibleReanswers(@Param("parentAnswerId") UUID parentAnswerId,
                               @Param("requesterId") UUID requesterId,
                               @Param("blockedIds") UUID[] blockedIds);

    /**
     * Atomic clamp-at-zero increment/decrement of the denormalised
     * {@code replyCount}. Mirrors {@code PostCommentRepository.updateReplyCount}
     * so a high-traffic question never produces negative counters.
     */
    @Modifying
    @Query("UPDATE question_answers SET reply_count = GREATEST(reply_count + :delta, 0) WHERE id = :id")
    void updateReplyCount(@Param("id") UUID id, @Param("delta") long delta);

    /**
     * Post-update read of the denormalised {@code replyCount}. Scalar select
     * rather than re-reading the whole answer, for the same reason as
     * {@code QuestionRepository.findAnswerCount}.
     */
    @Query("SELECT reply_count FROM question_answers WHERE id = :id")
    Long findReplyCount(@Param("id") UUID id);

    /**
     * Atomic clamp-at-zero increment/decrement of the denormalised
     * {@code reactionCount}. Mirrors {@code PostCommentRepository.updateReactionCount}
     * — using entity setter + save was racy and would silently lose updates
     * under concurrent reactions, causing the counter to drift below the
     * actual reaction-row count.
     */
    @Modifying
    @Query("UPDATE question_answers SET reaction_count = GREATEST(reaction_count + :delta, 0) WHERE id = :id")
    void updateReactionCount(@Param("id") UUID id, @Param("delta") long delta);

    // ── Reconciliation source-of-truth queries ─────────────────────────────

    // Both counters are maintained at publication, not at insert, so the
    // source-of-truth rebuild has to apply the same moderation filter — otherwise
    // a reconcile would fold every held answer back into the public count.

    /** Live, published top-level answers on a question. Used to rebuild {@code question.answerCount}. */
    @Query("""
        SELECT COUNT(*) FROM question_answers a
        WHERE a.question_id = :questionId
          AND a.parent_answer_id IS NULL
          AND a.deleted_at IS NULL
          AND (a.moderation_status IS NULL OR a.moderation_status = 'APPROVED')
        """)
    long countLiveTopLevelByQuestionId(@Param("questionId") UUID questionId);

    /** Live, published reanswers under a parent answer. Used to rebuild {@code answer.replyCount}. */
    @Query("""
        SELECT COUNT(*) FROM question_answers a
        WHERE a.parent_answer_id = :parentId
          AND a.deleted_at IS NULL
          AND (a.moderation_status IS NULL OR a.moderation_status = 'APPROVED')
        """)
    long countLiveRepliesByParentId(@Param("parentId") UUID parentId);

    // ── Bulk reconcile from source-of-truth row counts ──────────────────────

    @Modifying
    @Query(value = """
        UPDATE question_answers SET reaction_count = (
            SELECT COUNT(*) FROM answer_reactions r WHERE r.answer_id = question_answers.id
        )
        """)
    int bulkReconcileReactionCount();

    @Modifying
    @Query(value = """
        UPDATE question_answers parent SET reply_count = (
            SELECT COUNT(*) FROM question_answers a
            WHERE a.parent_answer_id = parent.id AND a.deleted_at IS NULL
              AND (a.moderation_status IS NULL OR a.moderation_status = 'APPROVED')
        )
        """)
    int bulkReconcileReplyCount();

    /**
     * Pre-cascade lookup — every answer ID under a question, used to drive the
     * S3 cleanup pass before the rows themselves are deleted.
     */
    @Query("SELECT id FROM question_answers WHERE question_id = :questionId")
    List<UUID> findIdsByQuestionId(@Param("questionId") UUID questionId);

    /** S3 keys we need to delete from object storage before the row is dropped. */
    @Query(value = """
        SELECT media_s3_key, media_thumbnail_s3_key, voice_s3_key
        FROM question_answers
        WHERE question_id = :questionId
        """, rowMapperClass = ObjectArrayRowMapper.class)
    List<Object[]> findMediaKeysByQuestionId(@Param("questionId") UUID questionId);

    /** Cascade purge — used when the parent question is hard-deleted. */
    @Modifying
    @Query("DELETE FROM question_answers WHERE question_id = :questionId")
    int deleteAllByQuestionId(@Param("questionId") UUID questionId);

    /**
     * Bulk fetch of {@code (answerId, reactionType)} for a viewer over a page
     * of answers — supports rendering "myReaction" without N round-trips.
     */
    default List<Object[]> findMyReactionsForAnswers(UUID userId, List<UUID> answerIds) {
        return findMyReactionsForAnswersArr(userId, Sql.uuids(answerIds));
    }

    @Query(value = """
        SELECT answer_id, reaction_type
        FROM answer_reactions
        WHERE user_id = :userId
          AND answer_id = ANY(:answerIds)
        """, rowMapperClass = ObjectArrayRowMapper.class)
    List<Object[]> findMyReactionsForAnswersArr(@Param("userId") UUID userId, @Param("answerIds") UUID[] answerIds);

    // ── Full-text search on answer body (block-aware) ──────────────
    @Query(value = """
        SELECT a.id, ts_rank_cd(to_tsvector('simple', coalesce(a.body, '')),
                                websearch_to_tsquery('simple', :q)) AS score
        FROM question_answers a
        WHERE a.deleted_at IS NULL
          AND to_tsvector('simple', coalesce(a.body, ''))
              @@ websearch_to_tsquery('simple', :q)
          AND (a.moderation_status IS NULL OR a.moderation_status = 'APPROVED')
          AND (CAST(:blockedIds AS uuid[]) IS NULL
               OR a.author_id <> ALL(CAST(:blockedIds AS uuid[])))
        ORDER BY score DESC, a.created_at DESC
        LIMIT :limit
        """, rowMapperClass = ObjectArrayRowMapper.class)
    List<Object[]> searchFts(@Param("q") String q,
                              @Param("blockedIds") java.util.UUID[] blockedIds,
                              @Param("limit") int limit);

    /** Detaches every reanswer of a question from its parent (the self-FK blocks a bulk delete otherwise). */
    @Modifying
    @Query("UPDATE question_answers SET parent_answer_id = NULL WHERE question_id = :questionId")
    int clearParentsByQuestionId(@Param("questionId") UUID questionId);

    /** Replies of the given answers, oldest first — rows only; {@code QuestionAnswerHydrator} attaches them. */
    @ak.dev.nibras.app.common.jdbc.hydration.Unhydrated
    @Query("SELECT * FROM question_answers WHERE parent_answer_id = ANY(:parentIds) ORDER BY created_at ASC")
    List<QuestionAnswer> findRepliesOf(@Param("parentIds") UUID[] parentIds);
}
