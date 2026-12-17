package ak.dev.nibras.app.admin.logs;

import ak.dev.nibras.app.common.jdbc.JdbcRepo;
import org.springframework.data.jdbc.repository.query.Query;

import java.util.List;
import java.util.UUID;

public interface LogAlertRuleRepository extends JdbcRepo<LogAlertRule, UUID> {

    @Query("SELECT * FROM log_alert_rules WHERE enabled = TRUE")
    List<LogAlertRule> enabledRules();
}
