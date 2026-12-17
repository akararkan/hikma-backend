package ak.dev.nibras.app.security.login.repository;

import ak.dev.nibras.app.security.login.entity.LoginEvent;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import ak.dev.nibras.app.common.jdbc.JdbcRepo;
import ak.dev.nibras.app.common.jdbc.ObjectArrayRowMapper;
import ak.dev.nibras.app.common.jdbc.Paging;
import org.springframework.data.jdbc.repository.query.Modifying;
import org.springframework.data.jdbc.repository.query.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.UUID;

@Repository
public interface LoginEventRepository extends JdbcRepo<LoginEvent, UUID> {

    default Page<LoginEvent> findByUserIdOrderByTsDesc(UUID userId, Pageable pageable) {
        return Paging.of(pageable,
                findByUserIdRows(userId, Paging.limit(pageable), Paging.offset(pageable)),
                () -> countByUserId(userId));
    }

    @Query("SELECT * FROM login_events WHERE user_id = :userId ORDER BY ts DESC LIMIT :limit OFFSET :offset")
    List<LoginEvent> findByUserIdRows(@Param("userId") UUID userId, @Param("limit") int limit,
                                      @Param("offset") long offset);

    long countByUserId(UUID userId);

    /** Distinct IPs this user has succeeded from — used to spot a new device/location. */
    @Query("""
        SELECT DISTINCT ip FROM login_events
        WHERE user_id = :userId AND outcome = 'SUCCESS' AND ip IS NOT NULL
        """)
    List<String> distinctSuccessfulIps(@Param("userId") UUID userId);

    // ── Log Explorer + alert sweeps + retention + GDPR (logs-audit.md) ────

    /** Global reader — every filter optional; feeds the Log Explorer + A4. */
    default Page<LoginEvent> explore(UUID userId, String ip, String outcome,
                                     java.time.LocalDateTime from, java.time.LocalDateTime to,
                                     Pageable pageable) {
        return Paging.of(pageable,
                exploreRows(userId, ip, outcome, from, to, Paging.limit(pageable), Paging.offset(pageable)),
                () -> exploreCount(userId, ip, outcome, from, to));
    }

    /** Optional filters: a NULL parameter switches its predicate off (the casts give NULLs a type). */
    String EXPLORE_WHERE = """
        WHERE (CAST(:userId AS uuid) IS NULL OR e.user_id = :userId)
          AND (CAST(:ip AS text) IS NULL OR e.ip = :ip)
          AND (CAST(:outcome AS text) IS NULL OR e.outcome = :outcome)
          AND (CAST(:from AS timestamp) IS NULL OR e.ts >= :from)
          AND (CAST(:to   AS timestamp) IS NULL OR e.ts <= :to)
        """;

    @Query("SELECT e.* FROM login_events e " + EXPLORE_WHERE + " ORDER BY e.ts DESC LIMIT :limit OFFSET :offset")
    List<LoginEvent> exploreRows(@Param("userId") UUID userId, @Param("ip") String ip,
                                 @Param("outcome") String outcome,
                                 @Param("from") java.time.LocalDateTime from,
                                 @Param("to") java.time.LocalDateTime to,
                                 @Param("limit") int limit, @Param("offset") long offset);

    @Query("SELECT COUNT(*) FROM login_events e " + EXPLORE_WHERE)
    long exploreCount(@Param("userId") UUID userId, @Param("ip") String ip,
                      @Param("outcome") String outcome,
                      @Param("from") java.time.LocalDateTime from,
                      @Param("to") java.time.LocalDateTime to);

    /** Failed-login burst per ACCOUNT (alert rule) — index-backed group scan. */
    @Query(value = """
        SELECT e.user_id, COUNT(*) FROM login_events e
        WHERE e.outcome = 'FAILED' AND e.ts >= :since AND e.user_id IS NOT NULL
        GROUP BY e.user_id HAVING COUNT(*) >= :threshold
        """, rowMapperClass = ObjectArrayRowMapper.class)
    List<Object[]> failedByUserSince(@Param("since") java.time.LocalDateTime since,
                                     @Param("threshold") long threshold);

    /** Failed-login burst per IP (alert rule). */
    @Query(value = """
        SELECT e.ip, COUNT(*) FROM login_events e
        WHERE e.outcome = 'FAILED' AND e.ts >= :since AND e.ip IS NOT NULL
        GROUP BY e.ip HAVING COUNT(*) >= :threshold
        """, rowMapperClass = ObjectArrayRowMapper.class)
    List<Object[]> failedByIpSince(@Param("since") java.time.LocalDateTime since,
                                   @Param("threshold") long threshold);

    @Modifying
    @Query("DELETE FROM login_events WHERE user_id = :userId")
    int purgeForUser(@Param("userId") UUID userId);

    @Modifying
    @Query("DELETE FROM login_events WHERE ts < :cutoff")
    int deleteOlderThan(@Param("cutoff") java.time.LocalDateTime cutoff);
}
