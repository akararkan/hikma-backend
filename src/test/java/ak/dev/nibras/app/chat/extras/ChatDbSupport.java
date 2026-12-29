package ak.dev.nibras.app.chat.extras;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.DefaultTransactionDefinition;

/**
 * BF1: runs SQL against the LOCAL development database inside ONE transaction that is always rolled back (nothing
 * persists). Skipped when the database or migration 020 (incl. 020-chat-maintenance-jobs-lease) is not there.
 */
public abstract class ChatDbSupport {

    protected DataSourceTransactionManager tm;
    protected TransactionStatus tx;
    protected NamedParameterJdbcTemplate jdbc;

    @BeforeEach
    void openDb() {
        try {
            DriverManagerDataSource ds = new DriverManagerDataSource(
                    System.getenv().getOrDefault("TEST_DB_URL", "jdbc:postgresql://localhost:5432/irc"),
                    System.getenv().getOrDefault("DB_USERNAME", "khi"), System.getenv().getOrDefault("DB_PASSWORD", ""));
            ds.getConnection().close();
            tm = new DataSourceTransactionManager(ds);
            jdbc = new NamedParameterJdbcTemplate(ds);
            Integer n = jdbc.getJdbcTemplate().queryForObject("""
                    SELECT count(*) FROM information_schema.columns WHERE
                      (table_name = 'chat_attachments' AND column_name IN ('view_once', 'claimed_by', 'taken_down_by'))
                      OR (table_name = 'chat_view_once_opens' AND column_name = 'attachment_id')
                      OR (table_name = 'chat_group_events' AND column_name = 'reminder_due_at')
                      OR (table_name = 'chat_group_event_rsvps' AND column_name = 'response')
                      OR (table_name = 'chat_maintenance_jobs' AND column_name = 'lease_until')""", Integer.class);
            Assumptions.assumeTrue(n != null && n == 7, "migration 020 not (fully) applied in this database");
            tx = tm.getTransaction(new DefaultTransactionDefinition());
        } catch (java.sql.SQLException | org.springframework.jdbc.CannotGetJdbcConnectionException e) {
            Assumptions.abort("no local database: " + e.getMessage());
        }
    }

    @AfterEach
    void rollback() { if (tx != null) tm.rollback(tx); }
}
