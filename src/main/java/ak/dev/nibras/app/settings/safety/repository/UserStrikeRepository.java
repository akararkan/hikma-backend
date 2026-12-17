package ak.dev.nibras.app.settings.safety.repository;

import ak.dev.nibras.app.common.jdbc.JdbcRepo;
import org.springframework.data.jdbc.repository.query.Query;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import ak.dev.nibras.app.settings.safety.entity.UserStrike;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

@Repository
public interface UserStrikeRepository extends JdbcRepo<UserStrike, UUID> {

    List<UserStrike> findByUserIdOrderByIssuedAtDesc(UUID userId);

    @Query("SELECT COUNT(*) FROM user_strikes WHERE user_id = :userId AND expires_at > :now")
        long countActive(@Param("userId") UUID userId, @Param("now") LocalDateTime now);

    // ── Admin ledger (safety-reports.md §3.8/§5) ──────────────────────────

    java.util.List<UserStrike> findByReportId(UUID reportId);

    Page<UserStrike> findAllByOrderByIssuedAtDesc(Pageable pageable);

    Page<UserStrike> findByUserIdOrderByIssuedAtDesc(UUID userId, Pageable pageable);

    @Query("SELECT COUNT(*) FROM user_strikes WHERE expires_at > :now")
        long countAllActive(@Param("now") LocalDateTime now);

    @Query("SELECT COUNT(*) FROM user_strikes WHERE issued_at >= :from")
        long countIssuedSince(@Param("from") LocalDateTime from);
}
