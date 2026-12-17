package ak.dev.nibras.app.qna.repository;

import ak.dev.nibras.app.common.jdbc.JdbcRepo;
import org.springframework.data.jdbc.repository.query.Query;
import org.springframework.data.jdbc.repository.query.Modifying;
import ak.dev.nibras.app.qna.entity.AnswerReaction;
import ak.dev.nibras.app.qna.entity.AnswerReactionId;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.Optional;
import java.util.UUID;

@Repository
public interface AnswerReactionRepository extends JdbcRepo<AnswerReaction, AnswerReactionId> {

    @Query("SELECT * FROM answer_reactions WHERE answer_id = :answerId AND user_id = :userId")
    Optional<AnswerReaction> findByAnswerIdAndUserId(@Param("answerId") UUID answerId, @Param("userId") UUID userId);

    @Query("SELECT EXISTS (SELECT 1 FROM answer_reactions WHERE answer_id = :answerId AND user_id = :userId)")
    boolean existsByAnswerIdAndUserId(@Param("answerId") UUID answerId, @Param("userId") UUID userId);

    @Query("SELECT COUNT(*) FROM answer_reactions WHERE answer_id = :answerId")
    long countByAnswerId(@Param("answerId") UUID answerId);

    /**
     * Bulk-purge every reaction on an answer. Called when the answer is soft-deleted
     * so the parent's denormalised counters and the user-facing "I reacted to this"
     * state both go back to clean baselines.
     */
    @Modifying
    @Query("DELETE FROM answer_reactions WHERE answer_id = :answerId")
    int deleteAllByAnswerId(@Param("answerId") UUID answerId);

    /** Cascade purge — every reaction on every answer under a question. */
    @Modifying
    @Query("""
        DELETE FROM answer_reactions WHERE answer_id IN (
            SELECT a.id FROM question_answers a WHERE a.question_id = :questionId
        )
        """)
    int deleteAllByQuestionId(@Param("questionId") UUID questionId);
}
