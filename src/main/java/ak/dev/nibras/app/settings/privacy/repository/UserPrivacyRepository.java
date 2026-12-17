package ak.dev.nibras.app.settings.privacy.repository;

import ak.dev.nibras.app.common.jdbc.JdbcRepo;
import ak.dev.nibras.app.settings.privacy.entity.UserPrivacy;
import org.springframework.stereotype.Repository;

import java.util.UUID;

@Repository
public interface UserPrivacyRepository extends JdbcRepo<UserPrivacy, UUID> {
}
