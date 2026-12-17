package ak.dev.nibras.app.admin.ops;

import ak.dev.nibras.app.common.jdbc.JdbcRepo;
import ak.dev.nibras.app.common.jdbc.Paging;
import org.springframework.data.jdbc.repository.query.Query;
import org.springframework.data.jdbc.repository.query.Modifying;
import java.util.List;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.repository.query.Param;

import java.time.LocalDateTime;
import java.util.UUID;

public interface DeadLetterRepository extends JdbcRepo<DeadLetter, UUID> {

    default Page<DeadLetter> browse(DeadLetter.Status status, String routingKey, Pageable pageable) {
        return Paging.of(pageable, browseRows(status, routingKey, Paging.limit(pageable), Paging.offset(pageable)), () -> browseCount(status, routingKey));
    }

    @Query("""
        SELECT * FROM dead_letters
        WHERE (CAST(:status AS text) IS NULL OR status = :status)
          AND (CAST(:routingKey AS text) IS NULL OR routing_key = :routingKey)
        ORDER BY received_at DESC
        LIMIT :limit OFFSET :offset
        """)
    List<DeadLetter> browseRows(@Param("status") DeadLetter.Status status, @Param("routingKey") String routingKey,
                            @Param("limit") int limit, @Param("offset") long offset);

    @Query("SELECT COUNT(*) FROM dead_letters WHERE (CAST(:status AS text) IS NULL OR status = :status) AND (CAST(:routingKey AS text) IS NULL OR routing_key = :routingKey)")
    long browseCount(@Param("status") DeadLetter.Status status, @Param("routingKey") String routingKey);

    @Query("SELECT COUNT(*) FROM dead_letters WHERE received_at >= :since")
    long countArrivedSince(@Param("since") LocalDateTime since);

    @Query("SELECT COUNT(*) FROM dead_letters WHERE status = :status")
    long countByStatusExact(@Param("status") DeadLetter.Status status);

    /** 90-day retention (logs-audit.md §7 dlq_events recommendation). */
    @Modifying
    @Query("DELETE FROM dead_letters WHERE received_at < :cutoff")
    int deleteOlderThan(@Param("cutoff") LocalDateTime cutoff);
}
