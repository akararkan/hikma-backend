package ak.dev.nibras.app.qna.repository;

import ak.dev.nibras.app.common.jdbc.JdbcRepo;
import ak.dev.nibras.app.common.jdbc.Paging;
import ak.dev.nibras.app.common.jdbc.Sql;
import org.springframework.data.jdbc.repository.query.Query;
import org.springframework.data.jdbc.repository.query.Modifying;
import ak.dev.nibras.app.qna.entity.QuestionSave;
import ak.dev.nibras.app.qna.entity.QuestionSaveId;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Set;
import java.util.UUID;

@Repository
public interface QuestionSaveRepository extends JdbcRepo<QuestionSave, QuestionSaveId> {

    boolean existsById(QuestionSaveId id);

    // ── Moderation-aware bookmark listings (docs/moderation/) ───────────────
    // A bookmark outlives the state of the thing it points at: a question saved
    // while it was published can be edited back into review, or rejected
    // outright. The saved list renders the full title and body, so without the
    // same predicate the feed queries carry it would hand held text to a reader
    // who is not its author — the one surface where a stale bookmark, not a
    // feed query, is the delivery mechanism. The author carve-out is kept so a
    // user who bookmarked their own question still sees it.

    default Page<QuestionSave> findVisibleByUserId(UUID userId, Pageable pageable) {
        return Paging.of(pageable,
                findVisibleByUserIdRows(userId, Paging.limit(pageable), Paging.offset(pageable)),
                () -> countVisibleByUserId(userId));
    }

    @Query("""
        SELECT s.*
        FROM question_saves s
        JOIN questions q ON q.id = s.question_id
        WHERE s.user_id = :userId
          AND (q.moderation_status IS NULL
               OR q.moderation_status = 'APPROVED'
               OR q.author_id = :userId)
        ORDER BY s.created_at DESC
        LIMIT :limit OFFSET :offset
        """)
    List<QuestionSave> findVisibleByUserIdRows(@Param("userId") UUID userId,
                                               @Param("limit") int limit, @Param("offset") long offset);

    @Query("""
        SELECT COUNT(*)
        FROM question_saves s
        JOIN questions q ON q.id = s.question_id
        WHERE s.user_id = :userId
          AND (q.moderation_status IS NULL
               OR q.moderation_status = 'APPROVED'
               OR q.author_id = :userId)
        """)
    long countVisibleByUserId(@Param("userId") UUID userId);

    default Page<QuestionSave> findVisibleByUserIdAndCollectionName(UUID userId, String collectionName,
                                                                    Pageable pageable) {
        return Paging.of(pageable,
                findVisibleByUserIdAndCollectionRows(userId, collectionName, Paging.limit(pageable), Paging.offset(pageable)),
                () -> countVisibleByUserIdAndCollection(userId, collectionName));
    }

    @Query("""
        SELECT s.*
        FROM question_saves s
        JOIN questions q ON q.id = s.question_id
        WHERE s.user_id = :userId
          AND s.collection_name = :collectionName
          AND (q.moderation_status IS NULL
               OR q.moderation_status = 'APPROVED'
               OR q.author_id = :userId)
        ORDER BY s.created_at DESC
        LIMIT :limit OFFSET :offset
        """)
    List<QuestionSave> findVisibleByUserIdAndCollectionRows(@Param("userId") UUID userId,
                                                            @Param("collectionName") String collectionName,
                                                            @Param("limit") int limit, @Param("offset") long offset);

    @Query("""
        SELECT COUNT(*)
        FROM question_saves s
        JOIN questions q ON q.id = s.question_id
        WHERE s.user_id = :userId
          AND s.collection_name = :collectionName
          AND (q.moderation_status IS NULL
               OR q.moderation_status = 'APPROVED'
               OR q.author_id = :userId)
        """)
    long countVisibleByUserIdAndCollection(@Param("userId") UUID userId,
                                           @Param("collectionName") String collectionName);

    @Query("""
        SELECT DISTINCT collection_name FROM question_saves
        WHERE user_id = :userId
        ORDER BY collection_name ASC
    """)
    List<String> findDistinctCollectionNamesByUserId(@Param("userId") UUID userId);

    /** Batch lookup so feed renders can mark isSaved per question without N+1 round trips. */
    default Set<UUID> findSavedQuestionIds(UUID userId, List<UUID> questionIds) {
        return new java.util.HashSet<>(findSavedQuestionIdsArr(userId, Sql.uuids(questionIds)));
    }

    @Query("SELECT question_id FROM question_saves WHERE user_id = :userId AND question_id = ANY(:questionIds)")
    List<UUID> findSavedQuestionIdsArr(@Param("userId") UUID userId, @Param("questionIds") UUID[] questionIds);

    @Modifying
    @Query("""
        UPDATE question_saves SET collection_name = :newName
        WHERE user_id = :userId AND collection_name = :oldName
    """)
    int renameCollection(@Param("userId") UUID userId,
                         @Param("oldName") String oldName,
                         @Param("newName") String newName);

    /** Source-of-truth count for the reconciler to rebuild {@code question.saveCount}. */
    @Query("SELECT COUNT(*) FROM question_saves WHERE question_id = :questionId")
    long countByQuestionId(@Param("questionId") UUID questionId);

    /** Cascade purge — used when the parent question is hard-deleted. */
    @Modifying
    @Query("DELETE FROM question_saves WHERE question_id = :questionId")
    int deleteAllByQuestionId(@Param("questionId") UUID questionId);
}
