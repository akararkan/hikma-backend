package ak.dev.nibras.app.qna.repository;

import ak.dev.nibras.app.common.jdbc.JdbcRepo;
import ak.dev.nibras.app.common.jdbc.Paging;
import ak.dev.nibras.app.common.jdbc.Sql;
import ak.dev.nibras.app.common.jdbc.ObjectArrayRowMapper;
import org.springframework.data.jdbc.repository.query.Query;
import org.springframework.data.jdbc.repository.query.Modifying;
import java.time.LocalDateTime;
import ak.dev.nibras.app.qna.entity.Question;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Repository;

import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * <h3>Moderation visibility</h3>
 * Every public read below carries the same predicate: a question is visible when
 * it was never scored ({@code moderationStatus IS NULL} — the pre-pipeline
 * archive and anything written while the classifier was off), when it cleared,
 * or when the viewer is its own author. Held and rejected questions are
 * therefore hidden from feeds, search and detail without a second filtering pass
 * in the service layer. {@link #adminBrowse} deliberately omits it: the review
 * queue exists precisely to look at what nobody else can see.
 */
@Repository
public interface QuestionRepository extends JdbcRepo<Question, UUID> {

    /** Admin browse (docs/admin/research-qna.md §4) — every filter optional. */
    default Page<Question> adminBrowse(ak.dev.nibras.app.qna.enums.QuestionStatus status, UUID authorId,
                                       String text, Boolean lockedOnly, Boolean unanswered, Pageable pageable) {
        return Paging.of(pageable,
                adminBrowseRows(status, authorId, text, lockedOnly, unanswered,
                        Paging.limit(pageable), Paging.offset(pageable)),
                () -> adminBrowseCount(status, authorId, text, lockedOnly, unanswered));
    }

    /** Optional filters: a NULL parameter switches its predicate off (the casts give NULLs a type). */
    String ADMIN_BROWSE_WHERE = """
        WHERE (CAST(:status AS text) IS NULL OR q.status = :status)
          AND (CAST(:authorId AS uuid) IS NULL OR q.author_id = :authorId)
          AND (CAST(:text AS text) IS NULL OR LOWER(q.title) LIKE LOWER('%' || CAST(:text AS text) || '%'))
          AND (CAST(:lockedOnly AS boolean) IS NULL OR q.answers_locked = :lockedOnly)
          AND (CAST(:unanswered AS boolean) IS NULL OR (q.answer_count = 0) = :unanswered)
          AND q.deleted_at IS NULL
        """;

    @Query("SELECT q.* FROM questions q " + ADMIN_BROWSE_WHERE
            + " ORDER BY q.created_at DESC LIMIT :limit OFFSET :offset")
    List<Question> adminBrowseRows(@Param("status") ak.dev.nibras.app.qna.enums.QuestionStatus status,
                                   @Param("authorId") UUID authorId,
                                   @Param("text") String text,
                                   @Param("lockedOnly") Boolean lockedOnly,
                                   @Param("unanswered") Boolean unanswered,
                                   @Param("limit") int limit, @Param("offset") long offset);

    @Query("SELECT COUNT(*) FROM questions q " + ADMIN_BROWSE_WHERE)
    long adminBrowseCount(@Param("status") ak.dev.nibras.app.qna.enums.QuestionStatus status,
                          @Param("authorId") UUID authorId,
                          @Param("text") String text,
                          @Param("lockedOnly") Boolean lockedOnly,
                          @Param("unanswered") Boolean unanswered);

    long countByDeletedAtIsNull();

    /**
     * Offset feed. Split out from the old derived finder so the moderation
     * predicate has a {@code viewerId} to grant the author-sees-own carve-out;
     * an anonymous viewer passes null and sees published questions only.
     */
    default Page<Question> findFeed(UUID viewerId, Pageable pageable) {
        return Paging.of(pageable,
                findFeedRows(viewerId, Paging.limit(pageable), Paging.offset(pageable)),
                () -> countFeed(viewerId));
    }

    /** Live questions a viewer may see: cleared by moderation, or their own. A NULL viewer matches no "own". */
    String FEED_WHERE = """
        WHERE q.deleted_at IS NULL
          AND (q.moderation_status IS NULL
               OR q.moderation_status = 'APPROVED'
               OR q.author_id = :viewerId)
        """;

    /** Live questions filed under any of {@code topicIds}, after a keyset position, newest first. */
    @Query("SELECT q.* FROM questions q " + FEED_WHERE + """
          AND q.author_id <> ALL(:blocked)
          AND EXISTS (SELECT 1 FROM question_topics qt WHERE qt.question_id = q.id AND qt.topic_id = ANY(:topicIds))
          AND (CAST(:afterTime AS timestamp) IS NULL
               OR (q.created_at, q.id) < (CAST(:afterTime AS timestamp), CAST(:afterId AS uuid)))
        ORDER BY q.created_at DESC, q.id DESC
        LIMIT :limit
        """)
    List<Question> findInTopicsKeyset(@Param("topicIds") Integer[] topicIds,
                                      @Param("viewerId") UUID viewerId,
                                      @Param("blocked") UUID[] blocked,
                                      @Param("afterTime") java.time.LocalDateTime afterTime,
                                      @Param("afterId") UUID afterId,
                                      @Param("limit") int limit);

    @Query("SELECT q.* FROM questions q " + FEED_WHERE + " ORDER BY q.created_at DESC LIMIT :limit OFFSET :offset")
    List<Question> findFeedRows(@Param("viewerId") UUID viewerId,
                                @Param("limit") int limit, @Param("offset") long offset);

    @Query("SELECT COUNT(*) FROM questions q " + FEED_WHERE)
    long countFeed(@Param("viewerId") UUID viewerId);

    /**
     * Every question the {@code irc-qna} index may legitimately hold. The
     * author-sees-own carve-out has no meaning here — Elasticsearch has one copy
     * per document and no viewer — so held and rejected rows are simply excluded.
     */
    default Page<Question> findIndexable(Pageable pageable) {
        return Paging.of(pageable,
                findIndexableRows(Paging.limit(pageable), Paging.offset(pageable)),
                this::countIndexable);
    }

    @Query("""
        SELECT * FROM questions
        WHERE deleted_at IS NULL
          AND (moderation_status IS NULL OR moderation_status = 'APPROVED')
        ORDER BY created_at DESC
        LIMIT :limit OFFSET :offset
        """)
    List<Question> findIndexableRows(@Param("limit") int limit, @Param("offset") long offset);

    @Query("""
        SELECT COUNT(*) FROM questions
        WHERE deleted_at IS NULL
          AND (moderation_status IS NULL OR moderation_status = 'APPROVED')
        """)
    long countIndexable();

    @Query(value = """
            SELECT CAST(date_trunc('day', q.created_at) AS date), COUNT(*)
            FROM questions q
            WHERE q.created_at >= :from AND q.deleted_at IS NULL
            GROUP BY 1 ORDER BY 1
            """, rowMapperClass = ObjectArrayRowMapper.class)
    List<Object[]> createdPerDay(@Param("from") java.time.LocalDateTime from);

    // Cursor-paginated feed. Author + profile are fetch-joined on every feed
    // variant: the card mapper reads author.getProfileImage(), and User.profile
    // is a non-proxyable mappedBy 1:1 — without the fetch each card costs an
    // author SELECT + a profile SELECT.
    // O(log n) deep paging that does not degrade as
    // the user scrolls. Split into two methods so :cursor has a concrete type
    // bound on Postgres.
    default List<Question> findFeedFirstPage(UUID viewerId, Pageable pageable) {
        return findFeedRows(viewerId, Paging.limit(pageable), Paging.offset(pageable));
    }

    default List<Question> findFeedAfter(UUID viewerId, java.time.LocalDateTime cursor, Pageable pageable) {
        return findFeedAfterRows(viewerId, cursor, Paging.limit(pageable), Paging.offset(pageable));
    }

    @Query("SELECT q.* FROM questions q " + FEED_WHERE
            + " AND q.created_at < :cursor ORDER BY q.created_at DESC LIMIT :limit OFFSET :offset")
    List<Question> findFeedAfterRows(@Param("viewerId") UUID viewerId,
                                     @Param("cursor") java.time.LocalDateTime cursor,
                                     @Param("limit") int limit, @Param("offset") long offset);

    // ── Block-aware feed variants ────────────────────────────────────
    // Drop questions whose author is in any block-relationship with the
    // viewer in the same query — no per-row scan, single index hit.

    default Page<Question> findFeedExcluding(UUID viewerId, List<UUID> blockedIds, Pageable pageable) {
        UUID[] blocked = Sql.uuids(blockedIds);
        return Paging.of(pageable,
                findFeedExcludingRows(viewerId, blocked, Paging.limit(pageable), Paging.offset(pageable)),
                () -> countFeedExcluding(viewerId, blocked));
    }

    @Query("SELECT q.* FROM questions q " + FEED_WHERE
            + " AND q.author_id <> ALL(:blockedIds) ORDER BY q.created_at DESC LIMIT :limit OFFSET :offset")
    List<Question> findFeedExcludingRows(@Param("viewerId") UUID viewerId,
                                         @Param("blockedIds") UUID[] blockedIds,
                                         @Param("limit") int limit, @Param("offset") long offset);

    @Query("SELECT COUNT(*) FROM questions q " + FEED_WHERE + " AND q.author_id <> ALL(:blockedIds)")
    long countFeedExcluding(@Param("viewerId") UUID viewerId, @Param("blockedIds") UUID[] blockedIds);

    default List<Question> findFeedFirstPageExcluding(UUID viewerId, List<UUID> blockedIds, Pageable pageable) {
        return findFeedExcludingRows(viewerId, Sql.uuids(blockedIds), Paging.limit(pageable), Paging.offset(pageable));
    }

    default List<Question> findFeedAfterExcluding(UUID viewerId, java.time.LocalDateTime cursor,
                                                  List<UUID> blockedIds, Pageable pageable) {
        return findFeedAfterExcludingRows(viewerId, cursor, Sql.uuids(blockedIds),
                Paging.limit(pageable), Paging.offset(pageable));
    }

    @Query("SELECT q.* FROM questions q " + FEED_WHERE
            + " AND q.created_at < :cursor AND q.author_id <> ALL(:blockedIds)"
            + " ORDER BY q.created_at DESC LIMIT :limit OFFSET :offset")
    List<Question> findFeedAfterExcludingRows(@Param("viewerId") UUID viewerId,
                                              @Param("cursor") java.time.LocalDateTime cursor,
                                              @Param("blockedIds") UUID[] blockedIds,
                                              @Param("limit") int limit, @Param("offset") long offset);

    // Following feed: questions from followed users
    default Page<Question> findFollowingFeed(UUID viewerId, List<UUID> authorIds, Pageable pageable) {
        UUID[] authors = Sql.uuids(authorIds);
        return Paging.of(pageable,
                findFollowingFeedRows(viewerId, authors, Paging.limit(pageable), Paging.offset(pageable)),
                () -> countFollowingFeed(viewerId, authors));
    }

    @Query("SELECT q.* FROM questions q " + FEED_WHERE
            + " AND q.author_id = ANY(:authorIds) ORDER BY q.created_at DESC LIMIT :limit OFFSET :offset")
    List<Question> findFollowingFeedRows(@Param("viewerId") UUID viewerId,
                                         @Param("authorIds") UUID[] authorIds,
                                         @Param("limit") int limit, @Param("offset") long offset);

    @Query("SELECT COUNT(*) FROM questions q " + FEED_WHERE + " AND q.author_id = ANY(:authorIds)")
    long countFollowingFeed(@Param("viewerId") UUID viewerId, @Param("authorIds") UUID[] authorIds);

    Page<Question> findByAuthorIdAndDeletedAtIsNullOrderByCreatedAtDesc(UUID authorId, Pageable pageable);

    /** Profile-stat count: a user's non-deleted questions. */
    long countByAuthorIdAndDeletedAtIsNull(UUID authorId);

    Optional<Question> findByIdAndDeletedAtIsNull(UUID id);

    /** Atomic view-count bump — runs in its own write tx so the read path can stay readOnly. */
    @Modifying
    @Query("UPDATE questions SET view_count = view_count + 1 WHERE id = :id")
    void incrementViewCount(@Param("id") UUID id);

    /** Atomic share-count bump — invoked by the share endpoint. */
    @Modifying
    @Query("UPDATE questions SET share_count = share_count + 1 WHERE id = :id")
    void incrementShareCount(@Param("id") UUID id);

    /**
     * Atomic clamp-at-zero increment/decrement of the denormalised
     * {@code answerCount}. Replaces the racy
     * {@code question.setAnswerCount(getAnswerCount() ± 1); save(question)}
     * which lost updates under concurrent answer creates/deletes.
     */
    @Modifying
    @Query("UPDATE questions SET answer_count = GREATEST(answer_count + :delta, 0) WHERE id = :id")
    void adjustAnswerCount(@Param("id") UUID id, @Param("delta") long delta);

    /**
     * Post-update read of the denormalised count. A scalar select rather than
     * re-reading the whole question: the publication path only needs the number.
     */
    @Query("SELECT answer_count FROM questions WHERE id = :id")
    Long findAnswerCount(@Param("id") UUID id);

    /**
     * Atomic {@code OPEN → ANSWERED}. Conditional in SQL so a question the author
     * closed or archived while an answer sat in moderation is not reopened when
     * that answer is finally released.
     */
    @Modifying
    @Query("UPDATE questions SET status = 'ANSWERED' WHERE id = :id AND status = 'OPEN'")
    void markAnsweredIfOpen(@Param("id") UUID id);

    /**
     * Atomic {@code ANSWERED → OPEN} once the last published answer is gone (deleted, or rejected after publication).
     * The mirror of {@link #markAnsweredIfOpen}: conditional in SQL so a CLOSED / ARCHIVED question keeps its status and a
     * question that still has an answer is left alone. {@code ANSWERED} only means "has at least one answer".
     */
    @Modifying
    @Query("UPDATE questions SET status = 'OPEN' WHERE id = :id AND status = 'ANSWERED' AND answer_count <= 0")
    void revertToOpenIfNoAnswers(@Param("id") UUID id);

    /** Batch-load (questionId, tagName) rows for a page of questions (D1) — avoids the per-row lazy N+1. */
    default List<Object[]> findTagsByQuestionIds(List<UUID> ids) {
        return findTagRows(Sql.uuids(ids));
    }

    @Query(value = "SELECT question_id, tag_name FROM question_tags WHERE question_id = ANY(:ids)",
           rowMapperClass = ObjectArrayRowMapper.class)
    List<Object[]> findTagRows(@Param("ids") UUID[] ids);

    // ── question_tags: the tag set of a question (written as a whole) ───────

    @Modifying
    @Query("DELETE FROM question_tags WHERE question_id = :id")
    int deleteTags(@Param("id") UUID id);

    @Modifying
    @Query("INSERT INTO question_tags (question_id, tag_name) SELECT :id, unnest(:tags)")
    int insertTags(@Param("id") UUID id, @Param("tags") String[] tags);

    /**
     * Atomic clamp-at-zero increment/decrement of {@code saveCount}. Mirrors
     * {@code PostRepository.adjustSaveCount}.
     */
    @Modifying
    @Query("UPDATE questions SET save_count = GREATEST(save_count + :delta, 0) WHERE id = :id")
    void adjustSaveCount(@Param("id") UUID id, @Param("delta") long delta);

    // ── Bulk reconcile from source-of-truth row counts ──────────────────────

    @Modifying
    @Query(value = """
        UPDATE questions SET answer_count = (
            SELECT COUNT(*) FROM question_answers a
            WHERE a.question_id = questions.id
              AND a.parent_answer_id IS NULL
              AND a.deleted_at IS NULL
              AND (a.moderation_status IS NULL OR a.moderation_status = 'APPROVED')
        )
        """)
    int bulkReconcileAnswerCount();

    @Modifying
    @Query(value = """
        UPDATE questions SET save_count = (
            SELECT COUNT(*) FROM question_saves s WHERE s.question_id = questions.id
        )
        """)
    int bulkReconcileSaveCount();

    // ── Full-text search (block-aware) ─────────────────────────────────
    // Per-query block exclusion — pass null/empty for anonymous viewers.
    // No author carve-out on these three: search is a discovery surface, and a
    // question that has not cleared is not discoverable even by the person who
    // wrote it — they reach it from their own profile instead.
    @Query(value = """
        SELECT q.id, ts_rank_cd(to_tsvector('simple',
                  coalesce(q.title,'') || ' ' || coalesce(q.body,'')),
                websearch_to_tsquery('simple', :q)) AS score
        FROM questions q
        WHERE q.deleted_at IS NULL
          AND to_tsvector('simple', coalesce(q.title,'') || ' ' || coalesce(q.body,''))
              @@ websearch_to_tsquery('simple', :q)
          AND (q.moderation_status IS NULL OR q.moderation_status = 'APPROVED')
          AND (CAST(:blockedIds AS uuid[]) IS NULL
               OR q.author_id <> ALL(CAST(:blockedIds AS uuid[])))
        ORDER BY score DESC, q.created_at DESC
        LIMIT :limit
        """, rowMapperClass = ObjectArrayRowMapper.class)
    List<Object[]> searchFts(@Param("q") String q,
                              @Param("blockedIds") java.util.UUID[] blockedIds,
                              @Param("limit") int limit);

    @Query(value = """
        SELECT q.id, similarity(coalesce(q.title,''), :q) AS score
        FROM questions q
        WHERE q.deleted_at IS NULL
          AND coalesce(q.title,'') % :q
          AND (q.moderation_status IS NULL OR q.moderation_status = 'APPROVED')
          AND (CAST(:blockedIds AS uuid[]) IS NULL
               OR q.author_id <> ALL(CAST(:blockedIds AS uuid[])))
        ORDER BY score DESC, q.created_at DESC
        LIMIT :limit
        """, rowMapperClass = ObjectArrayRowMapper.class)
    List<Object[]> searchTrgm(@Param("q") String q,
                               @Param("blockedIds") java.util.UUID[] blockedIds,
                               @Param("limit") int limit);

    /** Prefix-only typeahead for the instant search dropdown — block-aware. */
    @Query(value = """
        SELECT q.id,
               CASE WHEN LOWER(q.title) LIKE LOWER(:q || '%') THEN 1.0
                    ELSE similarity(coalesce(q.title,''), :q)
               END AS score
        FROM questions q
        WHERE q.deleted_at IS NULL
          AND (LOWER(q.title) LIKE LOWER(:q || '%')
            OR coalesce(q.title,'') % :q)
          AND (q.moderation_status IS NULL OR q.moderation_status = 'APPROVED')
          AND (CAST(:blockedIds AS uuid[]) IS NULL
               OR q.author_id <> ALL(CAST(:blockedIds AS uuid[])))
        ORDER BY score DESC, q.created_at DESC
        LIMIT :limit
        """, rowMapperClass = ObjectArrayRowMapper.class)
    List<Object[]> searchPrefix(@Param("q") String q,
                                 @Param("blockedIds") java.util.UUID[] blockedIds,
                                 @Param("limit") int limit);
}