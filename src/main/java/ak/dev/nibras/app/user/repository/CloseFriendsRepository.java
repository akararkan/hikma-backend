package ak.dev.nibras.app.user.repository;

import ak.dev.nibras.app.common.jdbc.JdbcRepo;
import ak.dev.nibras.app.common.jdbc.Paging;
import ak.dev.nibras.app.common.jdbc.ObjectArrayRowMapper;
import org.springframework.data.jdbc.repository.query.Query;
import java.util.List;
import ak.dev.nibras.app.user.entity.CloseFriendsList;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.Set;
import java.util.UUID;

@Repository
public interface CloseFriendsRepository
        extends JdbcRepo<CloseFriendsList, CloseFriendsList.CloseFriendsId> {

    default Page<CloseFriendsList> findByOwnerId(UUID ownerId, Pageable pageable) {
        return Paging.of(pageable,
                findByOwnerIdRows(ownerId, Paging.limit(pageable), Paging.offset(pageable)),
                () -> countByOwnerId(ownerId));
    }

    @Query("SELECT * FROM close_friends WHERE owner_id = :ownerId ORDER BY created_at DESC LIMIT :limit OFFSET :offset")
    java.util.List<CloseFriendsList> findByOwnerIdRows(@Param("ownerId") UUID ownerId,
                                                       @Param("limit") int limit, @Param("offset") long offset);

    @Query("SELECT COUNT(*) FROM close_friends WHERE owner_id = :ownerId")
    long countByOwnerId(@Param("ownerId") UUID ownerId);

    @Query("SELECT EXISTS (SELECT 1 FROM close_friends WHERE owner_id = :ownerId AND friend_id = :friendId)")
    boolean existsByIdOwnerIdAndIdFriendId(@Param("ownerId") UUID ownerId, @Param("friendId") UUID friendId);

    /** Set of friend IDs for a given owner — used for story visibility filtering. */
    default Set<UUID> findFriendIds(UUID ownerId) {
        return new java.util.HashSet<>(findFriendIdRows(ownerId));
    }

    @Query("SELECT friend_id FROM close_friends WHERE owner_id = :ownerId")
    java.util.List<UUID> findFriendIdRows(@Param("ownerId") UUID ownerId);

    // ── Admin analytics (users-roles.md §6.1) ─────────────────────────────

    /** Users with at least one close friend — the adoption numerator. */
    @Query("SELECT COUNT(DISTINCT owner_id) FROM close_friends")
    long countDistinctOwners();

    @Query("SELECT COUNT(*) FROM close_friends")
    long countEdges();

    /** List-size distribution, bucketed in SQL so one row per bucket comes back. */
    @Query(value = """
        SELECT b.bucket, COUNT(*) FROM (
            SELECT CASE WHEN COUNT(*) <= 5  THEN '1-5'
                        WHEN COUNT(*) <= 15 THEN '6-15'
                        WHEN COUNT(*) <= 50 THEN '16-50'
                        ELSE '50+' END AS bucket
            FROM close_friends GROUP BY owner_id) b
        GROUP BY b.bucket ORDER BY b.bucket
        """, rowMapperClass = ObjectArrayRowMapper.class)
    java.util.List<Object[]> sizeHistogram();
}
