package ak.dev.nibras.app.moderation.repository;

import ak.dev.nibras.app.common.jdbc.JdbcRepo;
import ak.dev.nibras.app.common.jdbc.Paging;
import ak.dev.nibras.app.common.jdbc.ObjectArrayRowMapper;
import org.springframework.data.jdbc.repository.query.Query;
import ak.dev.nibras.app.moderation.entity.ModerationCase;
import ak.dev.nibras.app.moderation.enums.ModeratedEntityType;
import ak.dev.nibras.app.moderation.enums.ModerationStatus;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
public interface ModerationCaseRepository extends JdbcRepo<ModerationCase, UUID> {

    /** Latest case for a content unit — the one whose verdict is authoritative. */
    Optional<ModerationCase> findFirstByEntityTypeAndEntityRefOrderByRevisionDesc(
            ModeratedEntityType entityType, String entityRef);

    List<ModerationCase> findByEntityTypeAndEntityRefOrderByRevisionDesc(
            ModeratedEntityType entityType, String entityRef);

    /**
     * SLA sweeper feed (§5.6): held past the deadline with no verdict. Ordered
     * oldest-first so the longest-waiting author is served first.
     */
    default List<ModerationCase> findBreachedHolds(LocalDateTime now, Pageable pageable) {
            return findBreachedHoldRows(now, Paging.limit(pageable), Paging.offset(pageable));
        }

        @Query("""
                SELECT * FROM moderation_cases
                WHERE status = 'PENDING'
                  AND hold_deadline <= :now
                ORDER BY hold_deadline ASC
                LIMIT :limit OFFSET :offset
                """)
        List<ModerationCase> findBreachedHoldRows(@Param("now") LocalDateTime now,
                                                  @Param("limit") int limit, @Param("offset") long offset);

    /**
     * Cases still inside their hold window that the inline attempt could not
     * decide — the worker retries these before the deadline bites.
     */
    default List<ModerationCase> findRetryable(LocalDateTime now, int maxAttempts, Pageable pageable) {
            return findRetryableRows(now, maxAttempts, Paging.limit(pageable), Paging.offset(pageable));
        }

        @Query("""
                SELECT * FROM moderation_cases
                WHERE status = 'PENDING'
                  AND hold_deadline > :now
                  AND attempts < :maxAttempts
                ORDER BY submitted_at ASC
                LIMIT :limit OFFSET :offset
                """)
        List<ModerationCase> findRetryableRows(@Param("now") LocalDateTime now,
                                               @Param("maxAttempts") int maxAttempts,
                                               @Param("limit") int limit, @Param("offset") long offset);

    /**
     * A verdict was reached but the content flip failed or never ran. Left alone
     * these are invisible failures — approved content that never publishes — so
     * the sweeper re-drives them.
     */
    default List<ModerationCase> findUnapplied(Pageable pageable) {
            return findUnappliedRows(Paging.limit(pageable), Paging.offset(pageable));
        }

        @Query("""
                SELECT * FROM moderation_cases
                WHERE applied_at IS NULL
                  AND status IN ('APPROVED', 'REJECTED')
                ORDER BY decided_at ASC
                LIMIT :limit OFFSET :offset
                """)
        List<ModerationCase> findUnappliedRows(@Param("limit") int limit, @Param("offset") long offset);

    /**
     * Cases parked in review that the classifier never actually saw — their hold
     * window expired while the inference service was unreachable. Once it is back,
     * these are re-scorable rather than human work: after an outage the queue
     * fills with content nobody has an opinion about.
     */
    default List<ModerationCase> findNeverScored(Pageable pageable) {
            return findNeverScoredRows(Paging.limit(pageable), Paging.offset(pageable));
        }

        @Query("""
                SELECT * FROM moderation_cases
                WHERE status = 'IN_REVIEW'
                  AND reason_code = 'SLA_BREACH'
                  AND model_version IS NULL
                ORDER BY submitted_at ASC
                LIMIT :limit OFFSET :offset
                """)
        List<ModerationCase> findNeverScoredRows(@Param("limit") int limit, @Param("offset") long offset);

    /** The review queue (§12.1), newest-risk-first when sorted by maxScore. */
    Page<ModerationCase> findByStatus(ModerationStatus status, Pageable pageable);

    Page<ModerationCase> findByStatusAndEntityType(ModerationStatus status,
                                                       ModeratedEntityType entityType,
                                                       Pageable pageable);

    Page<ModerationCase> findByStatusAndSlaBreached(ModerationStatus status,
                                                        boolean slaBreached,
                                                        Pageable pageable);

    long countByStatus(ModerationStatus status);

    long countByStatusAndSlaBreached(ModerationStatus status, boolean slaBreached);

    long countByStatusAndDecidedAtAfter(ModerationStatus status, LocalDateTime after);

    long countBySubmittedAtAfter(LocalDateTime after);

    /** Author history for the review screen — "has this account been here before?" (§12.1). */
    long countByAuthorIdAndStatus(UUID authorId, ModerationStatus status);

    /** Volume breakdown for the metrics endpoint (§12.5). */
    @Query(value = """
                SELECT entity_type, status, COUNT(*)
                FROM moderation_cases
                WHERE submitted_at >= :since
                GROUP BY entity_type, status
                """, rowMapperClass = ObjectArrayRowMapper.class)
        List<Object[]> countByTypeAndStatusSince(@Param("since") LocalDateTime since);

    /** Band breakdown: how much traffic the system decides without a human (§12.5). */
    @Query(value = """
                SELECT decided_by, status, COUNT(*)
                FROM moderation_cases
                WHERE submitted_at >= :since
                GROUP BY decided_by, status
                """, rowMapperClass = ObjectArrayRowMapper.class)
        List<Object[]> countByActorAndStatusSince(@Param("since") LocalDateTime since);

    /** Which label is actually driving verdicts — threshold-tuning signal (§12.5). */
    @Query(value = """
                SELECT max_label, COUNT(*), AVG(max_score)
                FROM moderation_cases
                WHERE submitted_at >= :since AND max_label IS NOT NULL
                GROUP BY max_label
                """, rowMapperClass = ObjectArrayRowMapper.class)
        List<Object[]> labelBreakdownSince(@Param("since") LocalDateTime since);

    /** Per-entity-type SLA compliance (§12.5). */
    @Query(value = """
                SELECT entity_type, COUNT(*), SUM(CASE WHEN sla_breached = true THEN 1 ELSE 0 END)
                FROM moderation_cases
                WHERE submitted_at >= :since
                GROUP BY entity_type
                """, rowMapperClass = ObjectArrayRowMapper.class)
        List<Object[]> slaBreakdownSince(@Param("since") LocalDateTime since);

    /** Author-visible status list — "what of mine is still pending?" */
    Page<ModerationCase> findByAuthorIdOrderBySubmittedAtDesc(UUID authorId, Pageable pageable);
}
