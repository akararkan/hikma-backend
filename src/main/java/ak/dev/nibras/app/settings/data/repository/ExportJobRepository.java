package ak.dev.nibras.app.settings.data.repository;

import ak.dev.nibras.app.common.jdbc.JdbcRepo;
import java.util.List;
import ak.dev.nibras.app.settings.data.entity.ExportJob;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.UUID;

@Repository
public interface ExportJobRepository extends JdbcRepo<ExportJob, UUID> {

    java.util.List<ExportJob> findByUserIdOrderByCreatedAtDesc(UUID userId);
}
