package ak.dev.nibras.app.admin.logs;

import ak.dev.nibras.app.common.jdbc.JdbcRepo;
import ak.dev.nibras.app.common.jdbc.Paging;
import org.springframework.data.jdbc.repository.query.Query;
import java.util.List;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.repository.query.Param;

import java.time.LocalDateTime;
import java.util.UUID;

public interface LogAlertFiringRepository extends JdbcRepo<LogAlertFiring, UUID> {

    default Page<LogAlertFiring> feed(LocalDateTime since, UUID ruleId, Pageable pageable) {
        return Paging.of(pageable, feedRows(since, ruleId, Paging.limit(pageable), Paging.offset(pageable)), () -> feedCount(since, ruleId));
    }

    @Query("""
        SELECT * FROM log_alert_firings
        WHERE (CAST(:since AS timestamp) IS NULL OR fired_at >= :since)
          AND (CAST(:ruleId AS uuid) IS NULL OR rule_id = :ruleId)
        ORDER BY fired_at DESC
        LIMIT :limit OFFSET :offset
        """)
    List<LogAlertFiring> feedRows(@Param("since") LocalDateTime since, @Param("ruleId") UUID ruleId,
                            @Param("limit") int limit, @Param("offset") long offset);

    @Query("SELECT COUNT(*) FROM log_alert_firings WHERE (CAST(:since AS timestamp) IS NULL OR fired_at >= :since) AND (CAST(:ruleId AS uuid) IS NULL OR rule_id = :ruleId)")
    long feedCount(@Param("since") LocalDateTime since, @Param("ruleId") UUID ruleId);

    /** Dedup probe so a persisting condition doesn't refire every sweep tick. */
    @Query("SELECT COUNT(*) FROM log_alert_firings WHERE dedup_key = :dedupKey AND fired_at >= :since")
    long countRecentByDedup(@Param("dedupKey") String dedupKey,
                            @Param("since") LocalDateTime since);
}
