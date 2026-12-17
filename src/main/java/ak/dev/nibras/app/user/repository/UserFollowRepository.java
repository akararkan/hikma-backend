package ak.dev.nibras.app.user.repository;

import ak.dev.nibras.app.common.jdbc.JdbcRepo;
import ak.dev.nibras.app.common.jdbc.Paging;
import ak.dev.nibras.app.common.jdbc.Sql;
import ak.dev.nibras.app.common.jdbc.ObjectArrayRowMapper;
import org.springframework.data.jdbc.repository.query.Query;
import org.springframework.data.jdbc.repository.query.Modifying;
import java.util.Collection;
import ak.dev.nibras.app.user.entity.UserFollow;
import ak.dev.nibras.app.user.entity.UserFollowId;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.UUID;

@Repository
public interface UserFollowRepository extends JdbcRepo<UserFollow, UserFollowId> {

    /**
     * All followers of a given user — User AND profile fetched in the same
     * query. The profile join matters: {@code User.profile} is a non-owning
     * (mappedBy) 1:1 that Hibernate cannot proxy, so without the fetch every
     * row on the followers page fires its own profile SELECT when the mapper
     * reads the avatar. Explicit countQuery: Spring Data cannot derive a
     * count from a fetch-join query.
     */
    default Page<UserFollow> findFollowers(UUID userId, Pageable pageable) {
        return Paging.of(pageable,
                findFollowerRows(userId, Paging.limit(pageable), Paging.offset(pageable)),
                () -> countByFollowingId(userId));
    }

    @Query("""
        SELECT uf.* FROM user_follows uf
        JOIN users f ON f.id = uf.follower_id
        WHERE uf.following_id = :userId
          AND f.deleted_at IS NULL
        ORDER BY uf.followed_at DESC
        LIMIT :limit OFFSET :offset
        """)
    List<UserFollow> findFollowerRows(@Param("userId") UUID userId,
                                      @Param("limit") int limit, @Param("offset") long offset);

    /** All users that a given user follows — User + profile fetched (see findFollowers). */
    default Page<UserFollow> findFollowing(UUID userId, Pageable pageable) {
        return Paging.of(pageable,
                findFollowingRows(userId, Paging.limit(pageable), Paging.offset(pageable)),
                () -> countByFollowerId(userId));
    }

    @Query("""
        SELECT uf.* FROM user_follows uf
        JOIN users f ON f.id = uf.following_id
        WHERE uf.follower_id = :userId
          AND f.deleted_at IS NULL
        ORDER BY uf.followed_at DESC
        LIMIT :limit OFFSET :offset
        """)
    List<UserFollow> findFollowingRows(@Param("userId") UUID userId,
                                       @Param("limit") int limit, @Param("offset") long offset);

    /**
     * Live follower total — the number behind {@code /users/{id}/stats},
     * {@code social-status} and the search index. Soft-deleted followers are
     * EXCLUDED, exactly as {@link #findFollowers} hides them: a deleted
     * account keeps its follow rows (the graph must survive a restore), so a
     * raw {@code COUNT(*)} drifted above the list it claims to summarise
     * ("8 followers" over a list of 5). One rule for the number and the rows.
     */
    @Query("""
        SELECT COUNT(*) FROM user_follows uf
        JOIN users f ON f.id = uf.follower_id
        WHERE uf.following_id = :userId
          AND f.deleted_at IS NULL
        """)
    long countByFollowingId(@Param("userId") UUID userId);

    /** Follower totals for a batch of users in one grouped scan (search reindex).
     *  Same rule as {@link #countByFollowingId}: deleted followers don't count. */
    default java.util.List<Object[]> countByFollowingIdIn(java.util.Collection<UUID> userIds) {
        return countByFollowingIdArr(Sql.uuids(userIds));
    }

    @Query(value = """
        SELECT uf.following_id, COUNT(*) FROM user_follows uf
        JOIN users f ON f.id = uf.follower_id
        WHERE uf.following_id = ANY(:userIds)
          AND f.deleted_at IS NULL
        GROUP BY uf.following_id
        """, rowMapperClass = ObjectArrayRowMapper.class)
    java.util.List<Object[]> countByFollowingIdArr(@Param("userIds") UUID[] userIds);

    /** Live following total — mirrors {@link #findFollowing}: a followed account
     *  that was deleted is neither listed nor counted. */
    @Query("""
        SELECT COUNT(*) FROM user_follows uf
        JOIN users f ON f.id = uf.following_id
        WHERE uf.follower_id = :userId
          AND f.deleted_at IS NULL
        """)
    long countByFollowerId(@Param("userId") UUID userId);

    @Query("SELECT EXISTS (SELECT 1 FROM user_follows WHERE follower_id = :followerId AND following_id = :followingId)")
    boolean isFollowing(@Param("followerId")  UUID followerId,
                        @Param("followingId") UUID followingId);

    /**
     * Returns just the follower UUIDs for a given user — used by the
     * RabbitMQ fan-out consumer to notify followers without loading full entities.
     * Pageable lets the consumer work in batches (e.g. first 500 followers).
     */
    default List<UUID> findFollowerIds(UUID userId, Pageable pageable) {
        return findFollowerIdRows(userId, Paging.limit(pageable), Paging.offset(pageable));
    }

    @Query("""
        SELECT uf.follower_id FROM user_follows uf
        JOIN users f ON f.id = uf.follower_id
        WHERE uf.following_id = :userId
          AND f.deleted_at IS NULL
        ORDER BY uf.followed_at DESC, uf.follower_id
        LIMIT :limit OFFSET :offset
        """)
    List<UUID> findFollowerIdRows(@Param("userId") UUID userId,
                                  @Param("limit") int limit, @Param("offset") long offset);

    /**
     * Returns the UUIDs of all users that a given user follows — used by
     * following-based feeds to fetch content from followed users.
     */
    @Query("""
        SELECT uf.following_id FROM user_follows uf
        JOIN users f ON f.id = uf.following_id
        WHERE uf.follower_id = :userId
          AND f.deleted_at IS NULL
        """)
    List<UUID> findFollowingIds(@Param("userId") UUID userId);

    /**
     * All follower IDs for story fan-out — capped to avoid OOM on viral accounts.
     * The SSE fan-out uses this; late followers will see the story on next tray load.
     */
    default List<UUID> findAllFollowerIds(UUID userId, Pageable pageable) {
        return findAllFollowerIdRows(userId, Paging.limit(pageable), Paging.offset(pageable));
    }

    @Query("""
        SELECT uf.follower_id FROM user_follows uf
        JOIN users f ON f.id = uf.follower_id
        WHERE uf.following_id = :userId
          AND f.deleted_at IS NULL
        ORDER BY uf.followed_at DESC
        LIMIT :limit OFFSET :offset
        """)
    List<UUID> findAllFollowerIdRows(@Param("userId") UUID userId,
                                     @Param("limit") int limit, @Param("offset") long offset);

    /**
     * Keyset-paginated follower scan for home-feed fan-out. Returns the next
     * page of follower IDs strictly greater than {@code afterId} (pass
     * {@code null} for the first page), ordered by {@code follower.id ASC}.
     *
     * <p>Why not {@link #findAllFollowerIds(UUID, Pageable)}? That call uses
     * offset pagination ({@code OFFSET N LIMIT M}). At page 100 it scans
     * 50,000 rows just to skip them. Keyset on the indexed follower id is
     * constant-time per page regardless of depth, so a viral account's
     * fan-out doesn't quadratically slow down as we walk through followers.</p>
     *
     * <p>Order does not match {@link #findAllFollowerIds} (this orders by id,
     * the other by followedAt DESC). For fan-out the visit order doesn't
     * matter — we just need every follower exactly once.</p>
     */
    default List<UUID> findFollowerIdsAfter(UUID userId, UUID afterId, Pageable pageable) {
        return findFollowerIdsAfterRows(userId, afterId, Paging.limit(pageable), Paging.offset(pageable));
    }

    /** Keyset page over follower ids; a NULL {@code afterId} starts from the beginning. */
    @Query("""
        SELECT uf.follower_id FROM user_follows uf
        JOIN users f ON f.id = uf.follower_id
        WHERE uf.following_id = :userId
          AND f.deleted_at IS NULL
          AND (CAST(:afterId AS uuid) IS NULL OR uf.follower_id > :afterId)
        ORDER BY uf.follower_id ASC
        LIMIT :limit OFFSET :offset
        """)
    List<UUID> findFollowerIdsAfterRows(@Param("userId") UUID userId, @Param("afterId") UUID afterId,
                                        @Param("limit") int limit, @Param("offset") long offset);

    /**
     * "Which of these users follow me?" — bulk mutual-follow probe for the
     * feed ranker. One round-trip for a whole page of authors; intersect the
     * result with the viewer's following set to get true mutuals.
     */
    default List<UUID> findFollowerIdsAmong(UUID userId, java.util.Collection<UUID> candidateIds) {
        return findFollowerIdsAmongArr(userId, Sql.uuids(candidateIds));
    }

    @Query("SELECT follower_id FROM user_follows WHERE following_id = :userId AND follower_id = ANY(:candidateIds)")
    List<UUID> findFollowerIdsAmongArr(@Param("userId") UUID userId, @Param("candidateIds") UUID[] candidateIds);

    /** Delete all follow rows between two users in both directions */
    @Modifying
    @Query("""
        DELETE FROM user_follows
        WHERE (follower_id = :a AND following_id = :b)
           OR (follower_id = :b AND following_id = :a)
        """)
    void deleteAllBetween(@Param("a") UUID a, @Param("b") UUID b);
}
