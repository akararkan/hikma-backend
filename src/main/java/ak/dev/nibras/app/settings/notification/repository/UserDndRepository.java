package ak.dev.nibras.app.settings.notification.repository;

import ak.dev.nibras.app.common.jdbc.JdbcRepo;
import ak.dev.nibras.app.settings.notification.entity.UserDnd;
import org.springframework.stereotype.Repository;

import java.util.UUID;

@Repository
public interface UserDndRepository extends JdbcRepo<UserDnd, UUID> {
}
