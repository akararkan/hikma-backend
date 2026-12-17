package ak.dev.nibras.app.qna.repository;

import ak.dev.nibras.app.common.jdbc.JdbcRepo;
import org.springframework.data.jdbc.repository.query.Query;
import org.springframework.data.jdbc.repository.query.Modifying;
import ak.dev.nibras.app.qna.entity.QuestionView;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.util.UUID;

@Repository
public interface QuestionViewRepository extends JdbcRepo<QuestionView, QuestionView.QuestionViewId> {

    /**
     * Atomic claim-this-pair-or-skip primitive — see
     * {@code PostViewRepository.tryRecord} for the contract.
     */
    @Modifying
    @Transactional
    @Query(value = """
        INSERT INTO question_views (question_id, user_id, first_viewed_at)
        VALUES (:questionId, :userId, NOW())
        ON CONFLICT (question_id, user_id) DO NOTHING
        """)
    int tryRecord(@Param("questionId") UUID questionId, @Param("userId") UUID userId);

    /** Cascade purge — used when the parent question is hard-deleted. */
    @Modifying
    @Query("DELETE FROM question_views WHERE question_id = :questionId")
    int deleteAllByQuestionId(@Param("questionId") UUID questionId);
}
