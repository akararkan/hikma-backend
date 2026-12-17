package ak.dev.nibras.app.user.repository;

import ak.dev.nibras.app.common.jdbc.JdbcRepo;
import ak.dev.nibras.app.common.jdbc.Paging;
import ak.dev.nibras.app.common.jdbc.Sql;
import ak.dev.nibras.app.common.jdbc.ObjectArrayRowMapper;
import org.springframework.data.jdbc.repository.query.Query;
import java.util.List;
import java.util.Collection;
import java.time.LocalDateTime;
import ak.dev.nibras.app.user.entity.UserRestriction;
import ak.dev.nibras.app.user.entity.UserRestrictionId;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.UUID;

@Repository
public interface UserRestrictionRepository
        extends JdbcRepo<UserRestriction, UserRestrictionId> {

    @Query("SELECT EXISTS (SELECT 1 FROM user_restrictions WHERE restrictor_id = :restrictorId AND restricted_id = :restrictedId)")
    boolean isRestricting(@Param("restrictorId") UUID restrictorId,
                          @Param("restrictedId")  UUID restrictedId);

    default Page<UserRestriction> findRestrictedUsers(UUID userId, Pageable pageable) {
        return Paging.of(pageable,
                findRestrictedUserRows(userId, Paging.limit(pageable), Paging.offset(pageable)),
                () -> countRestrictedUsers(userId));
    }

    String RESTRICTED_BY = """
        FROM user_restrictions ur
        JOIN users u ON u.id = ur.restricted_id
        WHERE ur.restrictor_id = :userId
          AND u.deleted_at IS NULL
        """;

    @Query("SELECT ur.* " + RESTRICTED_BY + " LIMIT :limit OFFSET :offset")
    java.util.List<UserRestriction> findRestrictedUserRows(@Param("userId") UUID userId,
                                                           @Param("limit") int limit, @Param("offset") long offset);

    @Query("SELECT COUNT(*) " + RESTRICTED_BY)
    long countRestrictedUsers(@Param("userId") UUID userId);

    /**
     * The subset of :candidateIds with a restriction relationship (either
     * direction) with :userId — bulk negative-signal filter for friend
     * suggestions, mirroring {@code UserBlockRepository.findBlockedAmong}.
     */
    default java.util.List<UUID> findRestrictedAmong(UUID userId, java.util.Collection<UUID> candidateIds) {
        return findRestrictedAmongArr(userId, Sql.uuids(candidateIds));
    }

    @Query("""
        SELECT CASE WHEN restrictor_id = :userId THEN restricted_id ELSE restrictor_id END
        FROM user_restrictions
        WHERE (restrictor_id = :userId AND restricted_id = ANY(:candidateIds))
           OR (restricted_id = :userId AND restrictor_id = ANY(:candidateIds))
        """)
    java.util.List<UUID> findRestrictedAmongArr(@Param("userId") UUID userId,
                                                @Param("candidateIds") UUID[] candidateIds);

    @Query("SELECT COUNT(*) FROM user_restrictions")
    long countAllRestrictions();

    @Query(value = """
            SELECT CAST(date_trunc('day', r.restricted_at) AS date), COUNT(*)
            FROM user_restrictions r WHERE r.restricted_at >= :from
            GROUP BY 1 ORDER BY 1
            """, rowMapperClass = ObjectArrayRowMapper.class)
    java.util.List<Object[]> restrictionsPerDay(@Param("from") java.time.LocalDateTime from);
}
