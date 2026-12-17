package ak.dev.nibras.app.admin.analytics;

import ak.dev.nibras.app.common.jdbc.JdbcRepo;
import org.springframework.data.jdbc.repository.query.Query;

import java.util.List;

public interface AnalyticsAlertConfigRepository extends JdbcRepo<AnalyticsAlertConfig, String> {

    @Query("SELECT * FROM analytics_alert_config WHERE enabled = TRUE")
    List<AnalyticsAlertConfig> enabledConfigs();
}
