package ak.dev.nibras.app.settings.discovery.repository;

import ak.dev.nibras.app.common.jdbc.JdbcRepo;
import ak.dev.nibras.app.settings.discovery.entity.UserDiscoverability;
import org.springframework.stereotype.Repository;

import java.util.UUID;

@Repository
public interface UserDiscoverabilityRepository extends JdbcRepo<UserDiscoverability, UUID> {
}
