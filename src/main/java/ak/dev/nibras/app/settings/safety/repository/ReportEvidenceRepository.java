package ak.dev.nibras.app.settings.safety.repository;

import ak.dev.nibras.app.common.jdbc.JdbcRepo;
import ak.dev.nibras.app.settings.safety.entity.ReportEvidence;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.Optional;
import java.util.UUID;

@Repository
public interface ReportEvidenceRepository extends JdbcRepo<ReportEvidence, UUID> {

    boolean existsByGroupKey(String groupKey);

    Optional<ReportEvidence> findByGroupKey(String groupKey);
}
