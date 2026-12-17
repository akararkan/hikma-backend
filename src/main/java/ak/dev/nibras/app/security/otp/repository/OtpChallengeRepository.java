package ak.dev.nibras.app.security.otp.repository;

import ak.dev.nibras.app.security.otp.entity.OtpChallenge;
import ak.dev.nibras.app.security.otp.enums.OtpPurpose;
import ak.dev.nibras.app.common.jdbc.JdbcRepo;
import ak.dev.nibras.app.common.jdbc.ObjectArrayRowMapper;
import org.springframework.data.jdbc.repository.query.Modifying;
import org.springframework.data.jdbc.repository.query.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.Optional;
import java.util.UUID;

@Repository
public interface OtpChallengeRepository extends JdbcRepo<OtpChallenge, UUID> {

    Optional<OtpChallenge> findFirstByDestinationHashAndPurposeAndConsumedAtIsNullOrderByCreatedAtDesc(
            String destinationHash, OtpPurpose purpose);

    /** Retention sweep (logs-audit.md §7): 180d on the indexed expiry column. */
    @Modifying
    @Query("DELETE FROM otp_challenges WHERE expires_at < :cutoff")
    int deleteExpiredBefore(@Param("cutoff") java.time.LocalDateTime cutoff);

    /** OTP-abuse alert rule: challenge volume inside the sweep window. */
    @Query("SELECT COUNT(*) FROM otp_challenges WHERE created_at >= :since")
    long countIssuedSince(@Param("since") java.time.LocalDateTime since);

    /** Aggregate-only admin surface (users-roles.md §5): challenge volume and
     *  outcome mix per purpose in a window — never row-level codes/hashes. */
    @Query(value = """
        SELECT c.purpose, COUNT(*),
               SUM(CASE WHEN c.consumed_at IS NOT NULL THEN 1 ELSE 0 END),
               SUM(CASE WHEN c.attempts >= 3 THEN 1 ELSE 0 END)
        FROM otp_challenges c WHERE c.created_at >= :since
        GROUP BY c.purpose
        """, rowMapperClass = ObjectArrayRowMapper.class)
    java.util.List<Object[]> statsByPurposeSince(@Param("since") java.time.LocalDateTime since);

    /** Burst detector: destinations hammered hardest in the window (hashes only). */
    @Query(value = """
        SELECT c.destination_hash, COUNT(*)
        FROM otp_challenges c WHERE c.created_at >= :since
        GROUP BY c.destination_hash
        HAVING COUNT(*) >= :threshold
        ORDER BY COUNT(*) DESC
        """, rowMapperClass = ObjectArrayRowMapper.class)
    java.util.List<Object[]> hotDestinationsSince(@Param("since") java.time.LocalDateTime since,
                                                  @Param("threshold") long threshold);
}
