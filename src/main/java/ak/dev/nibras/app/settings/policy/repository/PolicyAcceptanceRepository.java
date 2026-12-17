package ak.dev.nibras.app.settings.policy.repository;

import ak.dev.nibras.app.common.jdbc.JdbcRepo;
import org.springframework.data.jdbc.repository.query.Query;
import ak.dev.nibras.app.settings.policy.entity.PolicyAcceptance;
import ak.dev.nibras.app.settings.policy.entity.PolicyAcceptance.PolicyAcceptanceId;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.UUID;

@Repository
public interface PolicyAcceptanceRepository
        extends JdbcRepo<PolicyAcceptance, PolicyAcceptanceId> {

    @Query("SELECT * FROM policy_acceptances WHERE user_id = :userId")
        List<PolicyAcceptance> findByIdUserId(@Param("userId") UUID userId);
}
