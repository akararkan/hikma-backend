package ak.dev.nibras.app.settings.audit.repository;

import ak.dev.nibras.app.common.jdbc.JdbcRepo;
import ak.dev.nibras.app.common.jdbc.Paging;
import org.springframework.data.jdbc.repository.query.Query;
import org.springframework.data.jdbc.repository.query.Modifying;
import org.springframework.data.repository.query.Param;
import java.util.List;
import java.time.LocalDateTime;
import ak.dev.nibras.app.settings.audit.entity.SettingsAudit;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Repository;

import java.util.UUID;

@Repository
public interface SettingsAuditRepository extends JdbcRepo<SettingsAudit, UUID> {

    Page<SettingsAudit> findByUserIdOrderByCreatedAtDesc(UUID userId, Pageable pageable);

    // ── Log Explorer + retention + GDPR purge (logs-audit.md §4/§7/§8) ────

    /** Anchor-free time-range explore page (index-backed: idx (user_id, created_at) + PK order). */
    default Page<SettingsAudit> explore(UUID userId, java.time.LocalDateTime from, java.time.LocalDateTime to,
                                            Pageable pageable) {
            return Paging.of(pageable,
                    exploreRows(userId, from, to, Paging.limit(pageable), Paging.offset(pageable)),
                    () -> exploreCount(userId, from, to));
        }

        /** Optional filters: a NULL parameter switches its predicate off (the casts give NULLs a type). */
        String EXPLORE_WHERE = """
            WHERE (CAST(:userId AS uuid) IS NULL OR a.user_id = :userId)
              AND (CAST(:from AS timestamp) IS NULL OR a.created_at >= :from)
              AND (CAST(:to   AS timestamp) IS NULL OR a.created_at <= :to)
            """;

        @Query("SELECT a.* FROM settings_audit a " + EXPLORE_WHERE + " ORDER BY a.created_at DESC LIMIT :limit OFFSET :offset")
        List<SettingsAudit> exploreRows(@Param("userId") UUID userId,
                                        @Param("from") java.time.LocalDateTime from,
                                        @Param("to") java.time.LocalDateTime to,
                                        @Param("limit") int limit, @Param("offset") long offset);

        @Query("SELECT COUNT(*) FROM settings_audit a " + EXPLORE_WHERE)
        long exploreCount(@Param("userId") UUID userId,
                          @Param("from") java.time.LocalDateTime from,
                          @Param("to") java.time.LocalDateTime to);

    @Modifying
        @Query("DELETE FROM settings_audit WHERE user_id = :userId")
        int purgeForUser(@Param("userId") UUID userId);

    @Modifying
        @Query("DELETE FROM settings_audit WHERE created_at < :cutoff")
        int deleteOlderThan(@Param("cutoff") java.time.LocalDateTime cutoff);
}
