package ak.dev.nibras.app.moderation.workflow;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.DefaultTransactionDefinition;

import java.time.Instant;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Runs the workflow's SQL against the LOCAL development database inside ONE transaction that is always rolled back, so
 * nothing persists. Skipped when the database or migration 013 is not there (CI without Postgres).
 *
 * <p>The services under test use {@code TransactionTemplate}s built from a MOCK transaction manager: their
 * {@code execute(..)} just runs the callback on the connection this test's transaction already bound, so even the
 * {@code REQUIRES_NEW} intake participates in the rolled-back transaction.</p>
 */
abstract class WorkflowDbSupport {

    static final ObjectMapper MAPPER = new ObjectMapper().findAndRegisterModules();

    DataSourceTransactionManager tm;
    TransactionStatus tx;
    NamedParameterJdbcTemplate jdbc;
    WorkflowStore store;
    PlatformTransactionManager passthroughTm;
    SimpleMeterRegistry meters = new SimpleMeterRegistry();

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
                    SELECT count(*) FROM information_schema.tables WHERE table_name IN
                    ('media_moderation','moderation_model_results','moderation_jobs','moderation_outbox','moderation_actions','moderation_post_waits','moderation_vault')""", Integer.class);
            Assumptions.assumeTrue(n != null && n == 7, "migrations 013/014 not applied in this database");
            tx = tm.getTransaction(new DefaultTransactionDefinition());
            store = new WorkflowStore(jdbc, MAPPER);
            passthroughTm = mock(PlatformTransactionManager.class);
            when(passthroughTm.getTransaction(any())).thenReturn(mock(TransactionStatus.class));
        } catch (java.sql.SQLException | org.springframework.jdbc.CannotGetJdbcConnectionException e) {
            Assumptions.abort("no local database: " + e.getMessage());
        }
    }

    @AfterEach
    void rollback() { if (tx != null) tm.rollback(tx); }

    static WorkflowProperties enforcing() {
        WorkflowProperties p = new WorkflowProperties();
        p.setMode(WorkflowMode.ENFORCE);
        p.setGrandfatherBefore(Instant.parse("2020-01-01T00:00:00Z"));
        p.getRetry().setMaxAttempts(2);
        p.getRetry().setBackoffSeconds(new int[]{1});
        return p;
    }

    long count(String table, java.util.UUID asset) {
        String col = table.equals("moderation_outbox") ? "aggregate_id" : "asset_id";
        Long n = jdbc.queryForObject("SELECT count(*) FROM " + table + " WHERE " + col + " = :a", java.util.Map.of("a", asset), Long.class);
        return n == null ? 0 : n;
    }

    java.util.List<String> actions(java.util.UUID asset) {
        return store.timeline(asset).stream().map(WorkflowStore.Action::action).toList();
    }
}
