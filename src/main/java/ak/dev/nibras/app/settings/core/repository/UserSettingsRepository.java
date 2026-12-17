package ak.dev.nibras.app.settings.core.repository;

import ak.dev.nibras.app.common.jdbc.JdbcRepo;
import ak.dev.nibras.app.settings.core.entity.UserSettings;
import org.springframework.stereotype.Repository;

import java.util.UUID;

@Repository
public interface UserSettingsRepository extends JdbcRepo<UserSettings, UUID> {
}
