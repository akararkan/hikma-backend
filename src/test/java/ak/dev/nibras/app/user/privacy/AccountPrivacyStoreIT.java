package ak.dev.nibras.app.user.privacy;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.DefaultTransactionDefinition;

import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The store's SQL against the LOCAL development database, inside ONE transaction that is always rolled back —
 * nothing persists. If migration 024 is not applied yet, its two tables are created inside the same transaction
 * (PostgreSQL DDL is transactional, so they vanish on rollback). Uses three existing live users; skipped when the
 * database is unreachable or has fewer than three.
 */
class AccountPrivacyStoreIT {

    DataSourceTransactionManager tm;
    TransactionStatus tx;
    NamedParameterJdbcTemplate jdbc;
    AccountPrivacyStore store;
    UUID a, b, c;

    @BeforeEach
    void open() {
        try {
            DriverManagerDataSource ds = new DriverManagerDataSource(
                    System.getenv().getOrDefault("TEST_DB_URL", "jdbc:postgresql://localhost:5432/irc"),
                    System.getenv().getOrDefault("DB_USERNAME", "khi"), System.getenv().getOrDefault("DB_PASSWORD", ""));
            ds.getConnection().close();
            tm = new DataSourceTransactionManager(ds);
            jdbc = new NamedParameterJdbcTemplate(ds);
        } catch (Exception e) {
            Assumptions.assumeTrue(false, "local database unavailable: " + e.getMessage());
        }
        tx = tm.getTransaction(new DefaultTransactionDefinition());
        jdbc.getJdbcTemplate().execute("""
                CREATE TABLE IF NOT EXISTS user_account_privacy (user_id uuid PRIMARY KEY, is_private boolean NOT NULL DEFAULT false,
                  auto_approve_on_public boolean NOT NULL DEFAULT true, updated_at timestamptz NOT NULL DEFAULT now());
                CREATE TABLE IF NOT EXISTS follow_requests (requester_id uuid NOT NULL, target_id uuid NOT NULL,
                  created_at timestamptz NOT NULL DEFAULT now(), PRIMARY KEY (requester_id, target_id))
                """);
        List<UUID> ids = jdbc.queryForList("""
                SELECT id FROM users WHERE deleted_at IS NULL AND is_enabled
                   AND (suspended_until IS NULL OR suspended_until <= now()) ORDER BY id LIMIT 3
                """, new MapSqlParameterSource(), UUID.class);
        Assumptions.assumeTrue(ids.size() == 3, "need three live users in the dev database");
        a = ids.get(0); b = ids.get(1); c = ids.get(2);
        // isolate from whatever real rows exist for these users
        jdbc.update("DELETE FROM follow_requests WHERE requester_id IN (:a,:b,:c) OR target_id IN (:a,:b,:c)",
                new MapSqlParameterSource("a", a).addValue("b", b).addValue("c", c));
        jdbc.update("DELETE FROM user_account_privacy WHERE user_id IN (:a,:b,:c)",
                new MapSqlParameterSource("a", a).addValue("b", b).addValue("c", c));
        store = new AccountPrivacyStore(jdbc);
    }

    @AfterEach
    void rollback() { if (tx != null) tm.rollback(tx); }

    @Test
    void settingsUpsertAndPrivateLookup() {
        assertThat(store.settings(a)).isEmpty();
        store.upsert(a, true, false);
        assertThat(store.settings(a)).contains(new AccountPrivacyStore.Settings(true, false));
        assertThat(store.privateAmong(List.of(a, b))).containsExactly(a);
        assertThat(store.privateCount()).isGreaterThanOrEqualTo(1);
        store.upsert(a, false, true);
        assertThat(store.privateAmong(List.of(a, b))).isEmpty();
    }

    @Test
    void requestLifecycleListsAndCounts() {
        assertThat(store.insertRequest(b, a)).isTrue();
        assertThat(store.insertRequest(b, a)).as("idempotent").isFalse();
        assertThat(store.insertRequest(c, a)).isTrue();
        assertThat(store.requestExists(b, a)).isTrue();
        assertThat(store.incomingCount(a)).isEqualTo(2);
        assertThat(store.outgoingCount(b)).isEqualTo(1);
        assertThat(store.incoming(a, 0, 10)).extracting(AccountPrivacyStore.RequestRow::userId).containsExactlyInAnyOrder(b, c);
        assertThat(store.incoming(a, 0, 1)).hasSize(1);
        assertThat(store.outgoing(b, 0, 10)).extracting(AccountPrivacyStore.RequestRow::userId).containsExactly(a);
        assertThat(store.requestedAmong(b, List.of(a, c))).containsExactly(a);
        assertThat(store.allIncoming(a)).containsExactlyInAnyOrder(b, c);
        assertThat(store.createdSince(b, Instant.now().minusSeconds(3600))).isEqualTo(1);
        assertThat(store.deleteRequest(b, a)).isTrue();
        assertThat(store.deleteRequest(b, a)).isFalse();
        assertThat(store.incomingCount(a)).isEqualTo(1);
    }

    @Test
    void blockAndErasureCleanup() {
        store.insertRequest(b, a);
        store.insertRequest(a, b);
        store.insertRequest(c, a);
        store.upsert(a, true, true);
        assertThat(store.deleteBetween(a, b)).isEqualTo(2);
        assertThat(store.requestExists(c, a)).isTrue();
        assertThat(store.eraseUser(a)).isEqualTo(2);           // c→a request + a's settings row
        assertThat(store.incomingCount(a)).isZero();
        assertThat(store.settings(a)).isEmpty();
    }

    @Test
    void ttlPurge() {
        store.insertRequest(b, a);
        jdbc.update("UPDATE follow_requests SET created_at = now() - interval '40 days' WHERE requester_id = :b AND target_id = :a",
                new MapSqlParameterSource("a", a).addValue("b", b));
        store.insertRequest(c, a);
        assertThat(store.purgeOlderThan(Instant.now().minusSeconds(30L * 86400))).isGreaterThanOrEqualTo(1);
        assertThat(store.requestExists(b, a)).isFalse();
        assertThat(store.requestExists(c, a)).isTrue();
    }

    @Test
    void followEdgesAreReadFromUserFollows() {
        // read-only use of the real user_follows table: insert one edge in this rolled-back transaction
        jdbc.update("DELETE FROM user_follows WHERE (follower_id = :b AND following_id = :a) OR (follower_id = :a AND following_id = :b)",
                new MapSqlParameterSource("a", a).addValue("b", b));
        jdbc.update("INSERT INTO user_follows (follower_id, following_id, followed_at, created_at, updated_at) VALUES (:b, :a, now(), now(), now())",
                new MapSqlParameterSource("a", a).addValue("b", b));
        assertThat(store.followedAmong(b, Set.of(a, c))).containsExactly(a);
        assertThat(store.followersAmong(a, Set.of(b, c))).containsExactly(b);
        assertThat(store.followedAmong(a, Set.of(b))).isEmpty();
    }

    @Test
    void countPredicateExcludesPrivateAuthorsOnly() {
        store.upsert(a, true, true);
        store.upsert(b, false, true);
        Long n = jdbc.queryForObject("SELECT count(*) FROM (VALUES (CAST(:a AS uuid)), (CAST(:b AS uuid)), (CAST(:c AS uuid))) AS sd(author_id) WHERE"
                + PrivateAccountSql.SD_AUTHOR_NOT_PRIVATE,
                new MapSqlParameterSource("a", a).addValue("b", b).addValue("c", c), Long.class);
        assertThat(n).isEqualTo(2L);                     // b (explicitly public) and c (no row = public)
    }
}
