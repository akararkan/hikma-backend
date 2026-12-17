package ak.dev.nibras.app.security.twofa.repository;

import ak.dev.nibras.app.security.twofa.entity.RecoveryCode;
import ak.dev.nibras.app.common.jdbc.JdbcRepo;
import org.springframework.data.jdbc.repository.query.Modifying;
import org.springframework.data.jdbc.repository.query.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.UUID;

@Repository
public interface RecoveryCodeRepository extends JdbcRepo<RecoveryCode, UUID> {

    List<RecoveryCode> findByUserIdAndUsedAtIsNull(UUID userId);

    long countByUserIdAndUsedAtIsNull(UUID userId);

    @Modifying
    @Query("DELETE FROM recovery_codes WHERE user_id = :userId")
    void deleteAllForUser(@Param("userId") UUID userId);
}
