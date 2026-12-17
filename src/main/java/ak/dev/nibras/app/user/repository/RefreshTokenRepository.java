package ak.dev.nibras.app.user.repository;

import ak.dev.nibras.app.common.jdbc.JdbcRepo;
import ak.dev.nibras.app.common.jdbc.ObjectArrayRowMapper;
import org.springframework.data.jdbc.repository.query.Query;
import org.springframework.data.jdbc.repository.query.Modifying;
import ak.dev.nibras.app.user.entity.RefreshToken;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
public interface RefreshTokenRepository extends JdbcRepo<RefreshToken, UUID> {

    Optional<RefreshToken> findByToken(String token);

    // ── Session surfacing (spec §12) ─────────────────────────────────────────

    Optional<RefreshToken> findBySid(UUID sid);

    /** Active (non-revoked, unexpired) sessions for the Active Sessions screen. */
    @Query("""
        SELECT * FROM refresh_tokens
        WHERE user_id = :userId
          AND is_revoked = false
          AND expires_at > :now
        ORDER BY last_seen_at DESC NULLS LAST, created_at DESC
        """)
    List<RefreshToken> findActiveSessions(@Param("userId") UUID userId,
                                          @Param("now") LocalDateTime now);

    @Modifying
    @Query("""
        UPDATE refresh_tokens
        SET is_revoked = true, revoked_at = :now
        WHERE sid = :sid AND is_revoked = false
        """)
    int revokeBySid(@Param("sid") UUID sid, @Param("now") LocalDateTime now);

    @Modifying
    @Query("UPDATE refresh_tokens SET trusted_until = :until WHERE sid = :sid")
    int trustBySid(@Param("sid") UUID sid, @Param("until") LocalDateTime until);

    @Modifying
    @Query("UPDATE refresh_tokens SET is_revoked = true WHERE user_id = :userId AND is_revoked = false")
    void revokeAllForUser(@Param("userId") UUID userId);

    @Modifying
    @Query("UPDATE refresh_tokens SET is_revoked = true WHERE token = :token")
    void revokeByToken(@Param("token") String token);

    @Modifying
    @Query("DELETE FROM refresh_tokens WHERE user_id = :userId")
    void deleteAllByUserId(@Param("userId") UUID userId);

    /** Sessions-per-user distribution (users-roles.md §6): p50/p95/avg/max of
     *  live-session counts, computed in one aggregate over the grouped subquery. */
    @Query(value = """
        SELECT percentile_cont(0.5)  WITHIN GROUP (ORDER BY t.cnt),
               percentile_cont(0.95) WITHIN GROUP (ORDER BY t.cnt),
               AVG(t.cnt), MAX(t.cnt), COUNT(*)
        FROM (SELECT COUNT(*) AS cnt FROM refresh_tokens
              WHERE is_revoked = false GROUP BY user_id) t
        """, rowMapperClass = ObjectArrayRowMapper.class)
    List<Object[]> sessionsPerUserPercentiles();
}
