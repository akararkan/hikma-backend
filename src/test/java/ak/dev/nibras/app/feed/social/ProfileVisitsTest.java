package ak.dev.nibras.app.feed.social;

import ak.dev.nibras.app.feed.config.FeedProperties;
import ak.dev.nibras.app.feed.core.FeedMath;
import ak.dev.nibras.app.feed.store.ProfileVisitStore;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.DefaultTransactionDefinition;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/** Profile visits: a private ranking input — counted, capped, windowed, purged, and never recorded for anonymous or self views. */
class ProfileVisitsTest {

    // ── the formula (pure) ───────────────────────────────────────────────────

    @Test @DisplayName("visits raise relationship strength monotonically and with diminishing returns (ln(1+visits))")
    void visitsRaiseStrength() {
        FeedProperties.Social p = new FeedProperties().getSocial();
        double none = FeedMath.relStrength(p, false, 0, 0, 0, 0, 0);
        double some = FeedMath.relStrength(p, false, 0, 0, 3, 0, 0);
        double many = FeedMath.relStrength(p, false, 0, 0, 30, 0, 0);
        assertThat(some).isGreaterThan(none);
        assertThat(many).isGreaterThan(some);
        assertThat(many - some).isLessThan((some - none) * 3);                       // concave, not linear
        assertThat(FeedMath.relStrength(p, false, 0, 0, -5, 0, 0)).isEqualTo(none);  // never below the no-visit baseline
    }

    // ── recorder (no DB) ─────────────────────────────────────────────────────

    private ProfileVisitRecorder recorder(ProfileVisitStore store) {
        ThreadPoolTaskExecutor sync = new ThreadPoolTaskExecutor() {
            @Override public void execute(Runnable task) { task.run(); }
        };
        return new ProfileVisitRecorder(store, sync);
    }

    private void signedInAs(UUID id) {
        var user = new ak.dev.nibras.app.user.entity.User();
        user.setId(id);
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(user, null, List.of()));
    }

    @AfterEach
    void clearSecurity() { SecurityContextHolder.clearContext(); }

    @Test @DisplayName("a signed-in viewer's profile view is recorded; anonymous and self views are not")
    void recorderRules() {
        ProfileVisitStore store = mock(ProfileVisitStore.class);
        ProfileVisitRecorder r = recorder(store);
        UUID me = UUID.randomUUID(), other = UUID.randomUUID();

        r.onProfileViewed(other);                                       // anonymous
        verifyNoInteractions(store);
        signedInAs(me);
        r.onProfileViewed(me);                                          // self
        r.onProfileViewed(null);
        verifyNoInteractions(store);
        r.onProfileViewed(other);
        verify(store).record(me, other);
    }

    @Test @DisplayName("a failing store never breaks a profile read")
    void recorderSwallowsFailures() {
        ProfileVisitStore store = mock(ProfileVisitStore.class);
        when(store.record(any(), any())).thenThrow(new RuntimeException("db down"));
        signedInAs(UUID.randomUUID());
        recorder(store).onProfileViewed(UUID.randomUUID());          // must not throw
    }

    // ── store SQL (real Postgres, rolled back) ───────────────────────────────

    @Test @DisplayName("store: counted per day, capped, windowed, self-excluded, purged (real Postgres, rolled back)")
    void storeAgainstPostgres() {
        DataSourceTransactionManager tm;
        TransactionStatus tx;
        NamedParameterJdbcTemplate jdbc;
        try {
            DriverManagerDataSource ds = new DriverManagerDataSource(
                    System.getenv().getOrDefault("TEST_DB_URL", "jdbc:postgresql://localhost:5432/irc"),
                    System.getenv().getOrDefault("DB_USERNAME", "khi"), System.getenv().getOrDefault("DB_PASSWORD", ""));
            ds.getConnection().close();
            jdbc = new NamedParameterJdbcTemplate(ds);
            Integer n = jdbc.getJdbcTemplate().queryForObject("SELECT count(*) FROM information_schema.tables WHERE table_name = 'profile_visits'", Integer.class);
            Assumptions.assumeTrue(n != null && n == 1, "migration 016 not applied in this database");
            tm = new DataSourceTransactionManager(ds);
        } catch (java.sql.SQLException | org.springframework.jdbc.CannotGetJdbcConnectionException e) {
            Assumptions.abort("no local database: " + e.getMessage());
            return;
        }
        tx = tm.getTransaction(new DefaultTransactionDefinition());
        try {
            ProfileVisitStore store = new ProfileVisitStore(jdbc);
            UUID v = UUID.randomUUID(), a = UUID.randomUUID(), b = UUID.randomUUID();

            assertThat(store.record(v, v)).as("self visits are never stored").isFalse();
            assertThat(store.record(null, a)).isFalse();
            assertThat(store.record(v, a)).isTrue();
            store.record(v, a);
            store.record(v, a);
            store.record(v, b);
            Map<UUID, Double> got = store.recent(v, List.of(a, b, UUID.randomUUID()), 30);
            assertThat(got).containsEntry(a, 3.0).containsEntry(b, 1.0).hasSize(2);
            assertThat(store.recent(v, List.of(), 30)).isEmpty();
            assertThat(store.recent(UUID.randomUUID(), List.of(a), 30)).as("visits are per viewer").isEmpty();

            for (int i = 0; i < 80; i++) store.record(v, b);                         // a refresh loop cannot manufacture closeness
            assertThat(store.recent(v, List.of(b), 30).get(b)).isEqualTo(50.0);

            jdbc.getJdbcTemplate().update("UPDATE profile_visits SET day = CURRENT_DATE - 40 WHERE target_id = ?", a);
            assertThat(store.recent(v, List.of(a), 30)).as("outside the 30-day window").isEmpty();
            assertThat(store.purge()).isGreaterThanOrEqualTo(1);
            Integer left = jdbc.getJdbcTemplate().queryForObject("SELECT count(*) FROM profile_visits WHERE target_id = ?", Integer.class, a);
            assertThat(left).isZero();
        } finally {
            tm.rollback(tx);
        }
    }
}
