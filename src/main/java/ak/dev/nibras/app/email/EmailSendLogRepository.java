package ak.dev.nibras.app.email;

import ak.dev.nibras.app.common.jdbc.JdbcRepo;
import ak.dev.nibras.app.common.jdbc.ObjectArrayRowMapper;
import org.springframework.data.jdbc.repository.query.Query;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.repository.query.Param;

import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

public interface EmailSendLogRepository extends JdbcRepo<EmailSendLog, UUID> {

    Page<EmailSendLog> findAllByOrderByCreatedAtDesc(Pageable pageable);

    Page<EmailSendLog> findByRecipientIdOrderByCreatedAtDesc(UUID recipientId, Pageable pageable);

    @Query(value = """
            SELECT l.outcome, COUNT(*) FROM email_send_log l
            WHERE l.created_at >= :from AND l.created_at <= :to
            GROUP BY l.outcome
            """, rowMapperClass = ObjectArrayRowMapper.class)
        List<Object[]> countByOutcomeBetween(@Param("from") LocalDateTime from,
                                             @Param("to") LocalDateTime to);
}
