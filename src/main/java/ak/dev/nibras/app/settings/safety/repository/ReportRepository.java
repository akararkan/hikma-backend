package ak.dev.nibras.app.settings.safety.repository;

import ak.dev.nibras.app.common.jdbc.JdbcRepo;
import ak.dev.nibras.app.common.jdbc.Paging;
import ak.dev.nibras.app.common.jdbc.Sql;
import ak.dev.nibras.app.common.jdbc.ObjectArrayRowMapper;
import org.springframework.data.jdbc.repository.query.Query;
import java.util.List;
import java.time.LocalDateTime;
import ak.dev.nibras.app.settings.safety.entity.Report;
import ak.dev.nibras.app.settings.safety.enums.ReportState;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.Collection;
import java.util.Optional;
import java.util.UUID;

@Repository
public interface ReportRepository extends JdbcRepo<Report, UUID> {

    Page<Report> findByReporterIdOrderByCreatedAtDesc(UUID reporterId, Pageable pageable);

    /** Dedup probe: an already-open report by the same reporter for the same group. */
    Optional<Report> findFirstByReporterIdAndGroupKeyAndStateIn(UUID reporterId,
                                                                String groupKey,
                                                                Collection<ReportState> states);

    // ── Admin triage surface (docs/admin/safety-reports.md §4-5) ──────────

    Page<Report> findByStateInOrderByCreatedAtAsc(Collection<ReportState> states, Pageable pageable);

    Page<Report> findByTargetTypeAndTargetIdOrderByCreatedAtDesc(
            ak.dev.nibras.app.settings.safety.enums.ReportTargetType targetType,
            UUID targetId, Pageable pageable);

    java.util.List<Report> findByGroupKeyOrderByCreatedAtAsc(String groupKey);

    java.util.List<Report> findByGroupKeyAndStateIn(String groupKey, Collection<ReportState> states);

    default long countByStateIn(Collection<ReportState> states) {
        return countByStateArr(Sql.names(states));
    }

    @Query("SELECT COUNT(*) FROM reports WHERE state = ANY(:states)")
    long countByStateArr(@Param("states") String[] states);

    long countByState(ReportState state);

    /**
     * Edit / delete own posts: is a report about this target still open (submitted, being triaged or appealed)? While one is, a
     * post its author deleted forever keeps a hidden copy for the moderators.
     */
    default boolean hasOpenReport(ak.dev.nibras.app.settings.safety.enums.ReportTargetType type, UUID targetId) {
        return type != null && targetId != null
                && countOpenByTargetArr(type.name(), targetId,
                        Sql.names(List.of(ReportState.SUBMITTED, ReportState.TRIAGED, ReportState.APPEALED))) > 0;
    }

    @Query("SELECT COUNT(*) FROM reports WHERE target_type = :type AND target_id = :id AND state = ANY(:states)")
    long countOpenByTargetArr(@Param("type") String type, @Param("id") UUID id, @Param("states") String[] states);

    /**
     * The grouped triage queue — one row per (targetType, targetId, reason)
     * group with reporter count and age, oldest-first.
     */
    default java.util.List<Object[]> findOpenGroups(Collection<String> states, String targetType, String reason,
                                                    int limit, int offset) {
        return findOpenGroupRows(Sql.strings(states), targetType, reason, limit, offset);
    }

    @Query(value = """
            SELECT r.group_key,
                   MIN(CAST(r.target_type AS text)) AS target_type,
                   MIN(CAST(r.target_id AS text))   AS target_id,
                   MIN(CAST(r.reason AS text))      AS reason,
                   COUNT(DISTINCT r.reporter_id)    AS reporter_count,
                   COUNT(*)                         AS report_count,
                   MIN(r.created_at)                AS first_seen,
                   MAX(r.created_at)                AS last_seen,
                   MIN(CAST(r.state AS text))       AS state,
                   CAST((array_agg(r.id ORDER BY r.created_at ASC))[1] AS text)  AS first_report_id,
                   CAST((array_agg(r.id ORDER BY r.created_at DESC))[1] AS text) AS latest_report_id
            FROM reports r
            WHERE CAST(r.state AS text) = ANY(:states)
              AND (CAST(:targetType AS text) IS NULL OR CAST(r.target_type AS text) = :targetType)
              AND (CAST(:reason AS text) IS NULL OR CAST(r.reason AS text) = :reason)
            GROUP BY r.group_key
            ORDER BY MIN(r.created_at) ASC
            LIMIT :limit OFFSET :offset
            """, rowMapperClass = ObjectArrayRowMapper.class)
    java.util.List<Object[]> findOpenGroupRows(@Param("states") String[] states,
                                               @Param("targetType") String targetType,
                                               @Param("reason") String reason,
                                               @Param("limit") int limit,
                                               @Param("offset") int offset);

    @Query(value = """
            SELECT CAST(r.reason AS text), COUNT(*) FROM reports r
            WHERE r.created_at >= :from AND r.created_at <= :to
            GROUP BY 1 ORDER BY 2 DESC
            """, rowMapperClass = ObjectArrayRowMapper.class)
    java.util.List<Object[]> countByReasonBetween(@Param("from") java.time.LocalDateTime from,
                                                  @Param("to") java.time.LocalDateTime to);

    @Query(value = """
            SELECT CAST(r.state AS text), COUNT(*) FROM reports r GROUP BY 1
            """, rowMapperClass = ObjectArrayRowMapper.class)
    java.util.List<Object[]> countGroupedByState();

    /** Log-Explorer adapter: anchor-free time-range page (idx-backed by created_at order). */
    default Page<Report> exploreByTime(java.time.LocalDateTime from, java.time.LocalDateTime to, Pageable pageable) {
        return Paging.of(pageable,
                exploreByTimeRows(from, to, Paging.limit(pageable), Paging.offset(pageable)),
                () -> exploreByTimeCount(from, to));
    }

    String EXPLORE_BY_TIME_WHERE = """
        WHERE (CAST(:from AS timestamp) IS NULL OR r.created_at >= :from)
          AND (CAST(:to   AS timestamp) IS NULL OR r.created_at <= :to)
        """;

    @Query("SELECT r.* FROM reports r " + EXPLORE_BY_TIME_WHERE + " ORDER BY r.created_at DESC LIMIT :limit OFFSET :offset")
    java.util.List<Report> exploreByTimeRows(@Param("from") java.time.LocalDateTime from,
                                             @Param("to") java.time.LocalDateTime to,
                                             @Param("limit") int limit, @Param("offset") long offset);

    @Query("SELECT COUNT(*) FROM reports r " + EXPLORE_BY_TIME_WHERE)
    long exploreByTimeCount(@Param("from") java.time.LocalDateTime from,
                            @Param("to") java.time.LocalDateTime to);

    /** Pile-on alert rule: groups gaining ≥ threshold reports inside the window. */
    @Query(value = """
            SELECT r.group_key, COUNT(*) FROM reports r
            WHERE r.created_at >= :since
            GROUP BY r.group_key HAVING COUNT(*) >= :threshold
            """, rowMapperClass = ObjectArrayRowMapper.class)
    java.util.List<Object[]> pileOnGroupsSince(
            @Param("since") java.time.LocalDateTime since,
            @Param("threshold") long threshold);
}
