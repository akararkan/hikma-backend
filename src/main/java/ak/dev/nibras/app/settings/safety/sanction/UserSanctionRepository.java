package ak.dev.nibras.app.settings.safety.sanction;

import ak.dev.nibras.app.common.jdbc.JdbcRepo;
import org.springframework.data.jdbc.repository.query.Modifying;
import org.springframework.data.jdbc.repository.query.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

@Repository
public interface UserSanctionRepository extends JdbcRepo<UserSanction, UUID> {

    /** A member's sanction history, newest first. */
    @Query("SELECT * FROM user_sanctions WHERE user_id = :userId ORDER BY created_at DESC, id DESC")
    List<UserSanction> findByUser(@Param("userId") UUID userId);

    /** Not lifted and not ended (index {@code idx_user_sanctions_active}), after a keyset position. */
    @Query("""
        SELECT * FROM user_sanctions
        WHERE lifted_at IS NULL
          AND type <> 'WARNING'
          AND (ends_at IS NULL OR ends_at > :now)
          AND (CAST(:afterTime AS timestamp) IS NULL
               OR (created_at, id) < (CAST(:afterTime AS timestamp), CAST(:afterId AS uuid)))
        ORDER BY created_at DESC, id DESC
        LIMIT :limit
        """)
    List<UserSanction> findInForce(@Param("now") LocalDateTime now,
                                   @Param("afterTime") LocalDateTime afterTime,
                                   @Param("afterId") UUID afterId,
                                   @Param("limit") int limit);

    /**
     * Writes the two derived restriction columns — and only those, so that a
     * concurrent full-row save of the user cannot undo a sanction (the columns
     * are insert-only on the {@code User} aggregate).
     */
    @Modifying
    @Query("UPDATE users SET suspended_until = :suspendedUntil, posting_restricted_until = :postingUntil, "
            + "updated_at = LOCALTIMESTAMP WHERE id = :userId")
    int writeRestrictions(@Param("userId") UUID userId,
                          @Param("suspendedUntil") LocalDateTime suspendedUntil,
                          @Param("postingUntil") LocalDateTime postingUntil);
}
