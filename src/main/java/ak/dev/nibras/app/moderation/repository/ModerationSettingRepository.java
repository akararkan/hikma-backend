package ak.dev.nibras.app.moderation.repository;

import ak.dev.nibras.app.common.jdbc.JdbcRepo;
import ak.dev.nibras.app.moderation.entity.ModerationSetting;
import org.springframework.stereotype.Repository;

@Repository
public interface ModerationSettingRepository extends JdbcRepo<ModerationSetting, String> {
}
