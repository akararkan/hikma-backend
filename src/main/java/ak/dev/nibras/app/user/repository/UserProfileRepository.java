package ak.dev.nibras.app.user.repository;

import ak.dev.nibras.app.common.jdbc.JdbcRepo;
import ak.dev.nibras.app.common.jdbc.Paging;
import ak.dev.nibras.app.common.jdbc.Sql;
import org.springframework.data.jdbc.repository.query.Query;
import org.springframework.data.domain.Pageable;
import ak.dev.nibras.app.user.entity.UserProfile;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
public interface UserProfileRepository extends JdbcRepo<UserProfile, UUID> {

    Optional<UserProfile> findByUserId(UUID userId);

    /** Same row as {@link #findByUserId}: specializations always come with a profile read here. */
    default Optional<UserProfile> findByUserIdWithSpecializations(UUID userId) {
        return findByUserId(userId);
    }

    /** Bulk-load profiles by user IDs — used by suggestion hydration to avoid N+1. */
    default List<UserProfile> findAllByUserIdIn(java.util.Collection<UUID> userIds) {
        return findAllByUserIds(Sql.uuids(userIds));
    }

    @Query("SELECT * FROM user_profiles WHERE user_id = ANY(:userIds)")
    List<UserProfile> findAllByUserIds(@Param("userIds") UUID[] userIds);

    /**
     * Bulk profile load with specializations + topics — used by the
     * friend-suggestion scorer for interest overlap; a fixed number of queries
     * however many profiles are asked for.
     */
    default List<UserProfile> findAllByUserIdInWithSpecializations(java.util.Collection<UUID> userIds) {
        return findAllByUserIds(Sql.uuids(userIds));
    }

    /**
     * Colleagues: active users sharing the caller's institution — the
     * workplace/education candidate source for friend suggestions.
     */
    default List<UUID> findUserIdsByInstitution(String institution, UUID me, Pageable pageable) {
        return findUserIdsByInstitutionRows(institution, me, Paging.limit(pageable), Paging.offset(pageable));
    }

    @Query("""
        SELECT p.user_id FROM user_profiles p
        JOIN users u ON u.id = p.user_id
        WHERE p.user_id <> :me
          AND u.deleted_at IS NULL
          AND p.institution_name IS NOT NULL
          AND LOWER(p.institution_name) = LOWER(:institution)
        LIMIT :limit OFFSET :offset
        """)
    List<UUID> findUserIdsByInstitutionRows(@Param("institution") String institution, @Param("me") UUID me,
                                            @Param("limit") int limit, @Param("offset") long offset);

    /**
     * Profile rows only, for {@code UserHydrator}: the profile that rides along with a
     * {@code User} carries its columns, not its links / contacts / attachments / specializations.
     */
    @ak.dev.nibras.app.common.jdbc.hydration.Unhydrated
    @Query("SELECT * FROM user_profiles WHERE user_id = ANY(:userIds)")
    List<UserProfile> findRowsByUserIds(@Param("userIds") UUID[] userIds);
}
