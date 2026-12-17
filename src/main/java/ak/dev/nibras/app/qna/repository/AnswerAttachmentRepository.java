package ak.dev.nibras.app.qna.repository;

import ak.dev.nibras.app.common.jdbc.JdbcRepo;
import org.springframework.data.jdbc.repository.query.Query;
import org.springframework.data.jdbc.repository.query.Modifying;
import ak.dev.nibras.app.qna.entity.AnswerAttachment;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.UUID;

@Repository
public interface AnswerAttachmentRepository extends JdbcRepo<AnswerAttachment, UUID> {

    List<AnswerAttachment> findByAnswerIdOrderByDisplayOrderAsc(UUID answerId);

    @Modifying
    @Query("DELETE FROM answer_attachments WHERE answer_id = :answerId")
    void deleteAllByAnswerId(@Param("answerId") UUID answerId);

    /** S3 keys for cascade-cleanup before the rows themselves are deleted. */
    @Query("""
        SELECT att.s3_key FROM answer_attachments att
        JOIN question_answers a ON a.id = att.answer_id
        WHERE a.question_id = :questionId
        """)
    List<String> findS3KeysByQuestionId(@Param("questionId") UUID questionId);

    /** Cascade purge — used when the parent question is hard-deleted. */
    @Modifying
    @Query("""
        DELETE FROM answer_attachments
        WHERE answer_id IN (SELECT id FROM question_answers WHERE question_id = :questionId)
        """)
    int deleteAllByQuestionId(@Param("questionId") UUID questionId);

    @Query("SELECT * FROM answer_attachments WHERE answer_id = ANY(:answerIds) ORDER BY display_order ASC")
    List<AnswerAttachment> findByAnswerIds(@Param("answerIds") UUID[] answerIds);
}
