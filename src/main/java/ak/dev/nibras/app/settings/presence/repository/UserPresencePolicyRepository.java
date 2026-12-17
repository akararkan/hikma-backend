package ak.dev.nibras.app.settings.presence.repository;

import ak.dev.nibras.app.common.jdbc.JdbcRepo;
import ak.dev.nibras.app.settings.presence.entity.UserPresencePolicy;
import org.springframework.stereotype.Repository;

import java.util.UUID;

@Repository
public interface UserPresencePolicyRepository extends JdbcRepo<UserPresencePolicy, UUID> {
}
