package ak.dev.nibras.app.user.repository;

import ak.dev.nibras.app.common.jdbc.JdbcRepo;
import ak.dev.nibras.app.common.jdbc.Paging;
import ak.dev.nibras.app.common.jdbc.Sql;
import ak.dev.nibras.app.common.jdbc.ObjectArrayRowMapper;
import org.springframework.data.jdbc.repository.query.Query;
import java.time.LocalDateTime;
import ak.dev.nibras.app.user.entity.UserBlock;
import ak.dev.nibras.app.user.entity.UserBlockId;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.Collection;
import java.util.List;
import java.util.UUID;

@Repository
public interface UserBlockRepository extends JdbcRepo<UserBlock, UserBlockId> {

    @Query("SELECT EXISTS (SELECT 1 FROM user_blocks WHERE blocker_id = :blockerId AND blocked_id = :blockedId)")
    boolean isBlocking(@Param("blockerId") UUID blockerId,
                       @Param("blockedId") UUID blockedId);

    /** True if either user has blocked the other */
    @Query("""
        SELECT EXISTS (
            SELECT 1 FROM user_blocks
            WHERE (blocker_id = :a AND blocked_id = :b)
               OR (blocker_id = :b AND blocked_id = :a))
        """)
    boolean isBlockedBetween(@Param("a") UUID a, @Param("b") UUID b);

    default Page<UserBlock> findBlockedUsers(UUID userId, Pageable pageable) {
        return Paging.of(pageable,
                findBlockedUserRows(userId, Paging.limit(pageable), Paging.offset(pageable)),
                () -> countBlockedUsers(userId));
    }

    String BLOCKED_BY = """
        FROM user_blocks ub
        JOIN users u ON u.id = ub.blocked_id
        WHERE ub.blocker_id = :userId
          AND u.deleted_at IS NULL
        """;

    @Query("SELECT ub.* " + BLOCKED_BY + " LIMIT :limit OFFSET :offset")
    List<UserBlock> findBlockedUserRows(@Param("userId") UUID userId,
                                        @Param("limit") int limit, @Param("offset") long offset);

    @Query("SELECT COUNT(*) " + BLOCKED_BY)
    long countBlockedUsers(@Param("userId") UUID userId);

    /**
     * Returns the IDs of every user that has any block relationship with :userId
     * (either direction). Single round-trip — caller can filter feed queries
     * without per-row block checks.
     */
    @Query("""
        SELECT CASE WHEN blocker_id = :userId THEN blocked_id ELSE blocker_id END
        FROM user_blocks
        WHERE blocker_id = :userId OR blocked_id = :userId
        """)
    List<UUID> findAllRelatedBlockedIds(@Param("userId") UUID userId);

    /**
     * Returns the subset of :candidateIds that are in any block relationship with :userId.
     * Used to filter a known set of follow-target IDs in one DB call.
     */
    default List<UUID> findBlockedAmong(UUID userId, Collection<UUID> candidateIds) {
        return findBlockedAmongArr(userId, Sql.uuids(candidateIds));
    }

    @Query("""
        SELECT CASE WHEN blocker_id = :userId THEN blocked_id ELSE blocker_id END
        FROM user_blocks
        WHERE (blocker_id = :userId AND blocked_id = ANY(:candidateIds))
           OR (blocked_id = :userId AND blocker_id = ANY(:candidateIds))
        """)
    List<UUID> findBlockedAmongArr(@Param("userId") UUID userId, @Param("candidateIds") UUID[] candidateIds);

    // ── Admin aggregates (safety-reports.md §3.7) — population stats only ──

    @Query(value = """
            SELECT CAST(date_trunc('day', b.created_at) AS date), COUNT(*)
            FROM user_blocks b WHERE b.created_at >= :from
            GROUP BY 1 ORDER BY 1
            """, rowMapperClass = ObjectArrayRowMapper.class)
    List<Object[]> blocksPerDay(@Param("from") java.time.LocalDateTime from);

    /** Most-blocked users — a strong abuse signal needing no report to exist. */
    @Query(value = """
            SELECT b.blocked_id, COUNT(*) AS n FROM user_blocks b
            GROUP BY b.blocked_id ORDER BY n DESC LIMIT :limit
            """, rowMapperClass = ObjectArrayRowMapper.class)
    List<Object[]> topBlockedUsers(@Param("limit") int limit);

    @Query("SELECT COUNT(*) FROM user_blocks")
    long countAllBlocks();
}
