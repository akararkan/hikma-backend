package ak.dev.nibras.app.settings.data.erasure;

import ak.dev.nibras.app.chat.attachments.ChatMediaLifecycle;
import ak.dev.nibras.app.media.service.MediaDeleteService;
import ak.dev.nibras.app.post.cassandra.entity.PostByAuthorEntity;
import ak.dev.nibras.app.post.cassandra.repository.PostByAuthorRepository;
import ak.dev.nibras.app.search.SearchProperties;
import ak.dev.nibras.app.search.api.QueryLogService;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.*;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.DefaultTransactionDefinition;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Account erasure against the LOCAL development database inside ONE transaction that is always rolled back (nothing persists;
 * the erasure table is created inside the transaction when migration 021 is not applied yet). Skipped without Postgres.
 * Covers the tracked, retried orchestration and the real SQL of every step on the real tables.
 */
class AccountErasureIT {

    DataSourceTransactionManager tm;
    TransactionStatus tx;
    NamedParameterJdbcTemplate jdbc;
    AccountErasureStore store;
    RabbitTemplate rabbit;
    final UUID user = UUID.randomUUID();
    final UUID other = UUID.randomUUID();

    @BeforeEach
    void open() {
        try {
            DriverManagerDataSource ds = new DriverManagerDataSource(
                    System.getenv().getOrDefault("TEST_DB_URL", "jdbc:postgresql://localhost:5432/irc"),
                    System.getenv().getOrDefault("DB_USERNAME", "khi"), System.getenv().getOrDefault("DB_PASSWORD", ""));
            ds.getConnection().close();
            tm = new DataSourceTransactionManager(ds);
            jdbc = new NamedParameterJdbcTemplate(ds);
            tx = tm.getTransaction(new DefaultTransactionDefinition());
            jdbc.getJdbcTemplate().execute("""
                    CREATE TABLE IF NOT EXISTS account_erasure_steps (user_id uuid NOT NULL, phase varchar(16) NOT NULL, step varchar(64) NOT NULL,
                      status varchar(16) NOT NULL DEFAULT 'PENDING', attempts integer NOT NULL DEFAULT 0, reason varchar(64), last_error text,
                      requested_at timestamptz NOT NULL DEFAULT now(), updated_at timestamptz NOT NULL DEFAULT now(), done_at timestamptz,
                      PRIMARY KEY (user_id, phase, step))""");
            store = new AccountErasureStore(jdbc);
            rabbit = mock(RabbitTemplate.class);
        } catch (java.sql.SQLException | org.springframework.jdbc.CannotGetJdbcConnectionException e) {
            Assumptions.abort("no local database: " + e.getMessage());
        }
    }

    @AfterEach
    void rollback() { if (tx != null) tm.rollback(tx); }

    private AccountErasureOrchestrator orchestrator(List<AccountErasure.Step> steps) {
        AccountErasureOrchestrator o = new AccountErasureOrchestrator(steps, store, rabbit, new ObjectMapper(), new SimpleMeterRegistry());
        o.maxAttempts = 3;
        return o;
    }

    private static AccountErasure.Step step(String name, AccountErasure.Phase phase, ErasureSteps.StepBody body) {
        return new ErasureSteps.SimpleStep(name, phase, body);
    }

    private AccountErasureStore.Status status(AccountErasure.Phase p, String step) {
        return store.row(user, p, step).orElseThrow().status();
    }

    @Test @DisplayName("request → queued; each step tracked; a flaky step retries to DONE; a broken one ends FAILED; others unaffected")
    void orchestration() {
        AtomicInteger flaky = new AtomicInteger();
        List<AccountErasure.Step> steps = List.of(
                step("t.ok", AccountErasure.Phase.ERASE, u -> { }),
                step("t.flaky", AccountErasure.Phase.ERASE, u -> { if (flaky.incrementAndGet() < 2) throw new IllegalStateException("transient"); }),
                step("t.broken", AccountErasure.Phase.ERASE, u -> { throw new IllegalStateException("always"); }),
                step("t.deact", AccountErasure.Phase.DEACTIVATE, u -> { }));
        AccountErasureOrchestrator o = orchestrator(steps);

        o.request(user, Set.of(AccountErasure.Phase.ERASE), "test");
        verify(rabbit).send(eq("irc.topic.exchange"), eq(AccountErasureQueueConfig.RUN_KEY), any(Message.class));
        assertThat(store.rows(user)).extracting(AccountErasureStore.Row::status).containsOnly(AccountErasureStore.Status.PENDING);
        assertThat(store.rows(user)).hasSize(3);   // only the ERASE phase was requested

        AccountErasureOrchestrator.Result r1 = o.process(user, AccountErasure.Phase.ERASE);
        assertThat(r1.done()).isEqualTo(1);
        assertThat(r1.pending()).isEqualTo(2);
        assertThat(status(AccountErasure.Phase.ERASE, "t.flaky")).isEqualTo(AccountErasureStore.Status.RETRY);

        AccountErasureOrchestrator.Result r2 = o.process(user, AccountErasure.Phase.ERASE);
        assertThat(status(AccountErasure.Phase.ERASE, "t.ok")).isEqualTo(AccountErasureStore.Status.DONE);
        assertThat(status(AccountErasure.Phase.ERASE, "t.flaky")).isEqualTo(AccountErasureStore.Status.DONE);
        assertThat(r2.done()).isEqualTo(2);

        o.process(user, AccountErasure.Phase.ERASE);
        AccountErasureStore.Row broken = store.row(user, AccountErasure.Phase.ERASE, "t.broken").orElseThrow();
        assertThat(broken.status()).isEqualTo(AccountErasureStore.Status.FAILED);
        assertThat(broken.attempts()).isEqualTo(3);
        assertThat(broken.lastError()).contains("always");
        assertThat(o.process(user, AccountErasure.Phase.ERASE).complete()).isFalse();
        assertThat(flaky.get()).isEqualTo(2);   // a DONE step is never re-run by a later pass

        // an admin re-request resets everything, failed included; the run repeats (steps are idempotent)
        o.request(user, Set.of(AccountErasure.Phase.ERASE), "admin-retry");
        assertThat(store.row(user, AccountErasure.Phase.ERASE, "t.broken").orElseThrow().attempts()).isZero();
        assertThat(status(AccountErasure.Phase.ERASE, "t.ok")).isEqualTo(AccountErasureStore.Status.PENDING);
    }

    @Test @DisplayName("the claim is exclusive; an abandoned RUNNING claim becomes claimable after the stale window")
    void claimExclusivity() {
        store.request(user, AccountErasure.Phase.ERASE, List.of("t.x"), "test");
        assertThat(store.claim(user, AccountErasure.Phase.ERASE, "t.x", 5, 15)).contains(1);
        assertThat(store.claim(user, AccountErasure.Phase.ERASE, "t.x", 5, 15)).isEmpty();   // busy elsewhere
        jdbc.update("UPDATE account_erasure_steps SET updated_at = now() - interval '1 hour' WHERE user_id = :u", Map.of("u", user));
        assertThat(store.due(5, 15, 50)).contains(Map.entry(user, AccountErasure.Phase.ERASE));
        assertThat(store.claim(user, AccountErasure.Phase.ERASE, "t.x", 5, 15)).contains(2);
    }

    @Test @DisplayName("with the broker down the work runs inline instead of waiting")
    void brokerDownRunsInline() {
        doThrow(new org.springframework.amqp.AmqpConnectException(new java.net.ConnectException("down")))
                .when(rabbit).send(anyString(), anyString(), any(Message.class));
        AtomicInteger ran = new AtomicInteger();
        orchestrator(List.of(step("t.ok", AccountErasure.Phase.DEACTIVATE, u -> ran.incrementAndGet())))
                .request(user, Set.of(AccountErasure.Phase.DEACTIVATE), "test");
        assertThat(ran.get()).isEqualTo(1);
        assertThat(status(AccountErasure.Phase.DEACTIVATE, "t.ok")).isEqualTo(AccountErasureStore.Status.DONE);
    }

    @Test @DisplayName("a queue message with work left goes up the retry ladder, past the last rung to the DLQ")
    void retryLadder() throws Exception {
        AccountErasureOrchestrator o = orchestrator(List.of(step("t.broken", AccountErasure.Phase.ERASE, u -> { throw new IllegalStateException("x"); })));
        o.maxAttempts = 100;
        store.request(user, AccountErasure.Phase.ERASE, List.of("t.broken"), "test");
        o.onMessage(msg(user, "ERASE", 0));
        verify(rabbit).send(eq("irc.topic.exchange"), eq(AccountErasureQueueConfig.RETRY_KEY_PREFIX + 1), any(Message.class));
        o.onMessage(msg(user, "ERASE", AccountErasureQueueConfig.RETRY_TTL_SECONDS.length));
        verify(rabbit).send(eq("irc.topic.exchange"), eq(AccountErasureQueueConfig.DEAD_KEY), any(Message.class));
        o.onMessage(new Message("not json".getBytes(StandardCharsets.UTF_8)));   // unreadable → dropped, no throw
    }

    @Test @DisplayName("the real steps delete / anonymize the user's rows in feed, search, media, moderation — and nobody else's")
    void realStepsOnRealTables() throws Exception {
        UUID post = UUID.randomUUID();
        UUID asset = UUID.randomUUID();
        for (UUID u : List.of(user, other)) {   // some feed tables reference users(id); rolled back with everything else
            String h = u.toString().substring(0, 8).replaceAll("[0-9]", "x");   // usernames may hold at most 6 digits (change set 038), so keep it letters-only
            jdbc.update("""
                    INSERT INTO users (id, username, fname, lname, email, role, preferred_language, created_at, updated_at,
                      email_mentions_enabled, email_notifications_enabled, email_social_enabled, email_system_enabled,
                      is_account_non_expired, is_account_non_locked, is_credentials_non_expired, is_enabled, two_factor_enabled)
                    VALUES (:id, :un, 'Erasure', 'It', :em, 'USER', 'EN', now(), now(), false, false, false, false, true, true, true, true, false)
                    """, new MapSqlParameterSource("id", u).addValue("un", "erasure_it_" + h).addValue("em", "erasure_it_" + h + "@example.invalid"));
        }
        // feed
        jdbc.update("INSERT INTO profile_visits (viewer_id, target_id, day, visits) VALUES (:u, :o, current_date, 1), (:o, :u, current_date, 1), (:o, :o2, current_date, 1)",
                new MapSqlParameterSource("u", user).addValue("o", other).addValue("o2", UUID.randomUUID()));
        jdbc.update("INSERT INTO user_topic_scores (user_id, topic_id) VALUES (:u, 1)", Map.of("u", user));
        jdbc.update("INSERT INTO post_reaction_types (post_id, user_id, reaction_type) VALUES (:p, :u, 'LOVE')", Map.of("p", post, "u", user));
        jdbc.update("INSERT INTO user_privacy_settings (user_id) VALUES (:u)", Map.of("u", user));
        jdbc.update("INSERT INTO feed_muted_actors (viewer_id, actor_id) VALUES (:o, :u)", Map.of("o", other, "u", user));
        jdbc.update("INSERT INTO social_activity (id, actor_id, post_id, post_author_id, action_type) VALUES (:i, :o, :p, :u, 'LIKE')",
                Map.of("i", UUID.randomUUID(), "o", other, "p", post, "u", user));
        // search
        jdbc.update("INSERT INTO search_people (user_id, username, handle_key, searchable) VALUES (:u, 'erasure_it', 'erasureit', true)", Map.of("u", user));
        jdbc.update("INSERT INTO user_search_history (user_id, query_text) VALUES (:u, 'olive oil')", Map.of("u", user));
        // media + moderation
        jdbc.update("INSERT INTO media_assets (id, owner_id, type, status, created_at) VALUES (:a, :u, 'IMAGE', 'READY', now())", Map.of("a", asset, "u", user));
        jdbc.update("INSERT INTO media_moderation (asset_id, owner_id, surface, kind, mode, appeal_text) VALUES (:a, :u, 'POST_MEDIA', 'IMAGE', 'SHADOW', 'please look again')",
                Map.of("a", asset, "u", user));
        jdbc.update("INSERT INTO moderation_actions (asset_id, actor_type, actor, actor_id, action) VALUES (:a, 'OWNER', 'owner', :u, 'APPEAL_OPENED')", Map.of("a", asset, "u", user));

        SearchProperties sp = new SearchProperties();
        QueryLogService logs = new QueryLogService(jdbc, sp);
        PostByAuthorRepository posts = mock(PostByAuthorRepository.class);
        PostByAuthorEntity pe = new PostByAuthorEntity();
        pe.setPostId(post); pe.setCreatedAt(Instant.now());
        when(posts.firstPage(eq(user), anyInt())).thenReturn(List.of(pe));
        MediaDeleteService deletes = mock(MediaDeleteService.class);
        doAnswer(inv -> { jdbc.update("DELETE FROM media_assets WHERE id = :a", Map.of("a", inv.getArgument(0))); return null; })
                .when(deletes).deleteAssetNow(any());
        ChatMediaLifecycle chat = mock(ChatMediaLifecycle.class);

        ErasureSteps cfg = new ErasureSteps();
        List<AccountErasure.Step> steps = List.of(cfg.searchDeindexStep(jdbc), cfg.chatLiveStep(chat), cfg.searchEraseStep(jdbc, logs, posts, null),
                cfg.feedEraseStep(jdbc), cfg.mediaEraseStep(jdbc, deletes), cfg.moderationEraseStep(jdbc), cfg.chatEraseStep(jdbc, chat));
        AccountErasureOrchestrator o = orchestrator(steps);

        o.request(user, Set.of(AccountErasure.Phase.DEACTIVATE), "test");
        assertThat(o.process(user, AccountErasure.Phase.DEACTIVATE).complete()).isTrue();
        assertThat(jdbc.queryForObject("SELECT searchable FROM search_people WHERE user_id = :u", Map.of("u", user), Boolean.class)).isFalse();
        verify(chat).onAccountDisabled(user);

        o.request(user, Set.of(AccountErasure.Phase.ERASE), "test");
        AccountErasureOrchestrator.Result r = o.process(user, AccountErasure.Phase.ERASE);
        assertThat(store.rows(user)).filteredOn(x -> x.status() != AccountErasureStore.Status.DONE).isEmpty();
        assertThat(r.complete()).isTrue();

        assertThat(count("SELECT count(*) FROM profile_visits WHERE viewer_id = :u OR target_id = :u")).isZero();
        assertThat(count("SELECT count(*) FROM profile_visits WHERE viewer_id = :o", other)).isEqualTo(1);   // someone else's visit to a third person stays
        assertThat(count("SELECT count(*) FROM user_topic_scores WHERE user_id = :u")).isZero();
        assertThat(count("SELECT count(*) FROM post_reaction_types WHERE user_id = :u")).isZero();
        assertThat(count("SELECT count(*) FROM user_privacy_settings WHERE user_id = :u")).isZero();
        assertThat(count("SELECT count(*) FROM feed_muted_actors WHERE actor_id = :u")).isZero();
        assertThat(count("SELECT count(*) FROM social_activity WHERE post_author_id = :u")).isZero();
        assertThat(count("SELECT count(*) FROM search_people WHERE user_id = :u")).isZero();
        assertThat(count("SELECT count(*) FROM user_search_history WHERE user_id = :u")).isZero();
        assertThat(count("SELECT count(*) FROM media_assets WHERE owner_id = :u")).isZero();
        verify(deletes).deleteAssetNow(asset);
        verify(chat).onAccountDeleted(user);
        // moderation evidence kept, the user's own words gone
        assertThat(jdbc.queryForObject("SELECT appeal_text FROM media_moderation WHERE asset_id = :a", Map.of("a", asset), String.class)).isNull();
        // the append-only audit row is kept as evidence and carries no words of the user
        assertThat(jdbc.queryForObject("SELECT count(*) FROM moderation_actions WHERE asset_id = :a", Map.of("a", asset), Long.class)).isEqualTo(1L);

        // idempotent: a repeated erasure succeeds and changes nothing further
        o.request(user, Set.of(AccountErasure.Phase.DEACTIVATE, AccountErasure.Phase.ERASE), "repeat");
        assertThat(o.process(user, AccountErasure.Phase.ERASE).complete()).isTrue();
    }

    @Test @DisplayName("the query log rows of the user (still linkable within retention) are erased, other users' are not")
    void queryLogErasure() {
        SearchProperties sp = new SearchProperties();
        sp.getPrivacy().setHashSecret("it-secret");
        QueryLogService logs = new QueryLogService(jdbc, sp);
        String mine = logs.userHash(user);
        String theirs = logs.userHash(other);
        jdbc.update("INSERT INTO search_query_log (user_hash, query_norm) VALUES (:a, 'x'), (:b, 'y'), (NULL, 'z')", Map.of("a", mine, "b", theirs));
        assertThat(logs.eraseQueryLog(user)).isEqualTo(1);
        assertThat(count("SELECT count(*) FROM search_query_log WHERE user_hash = :h", mine)).isZero();
        assertThat(count("SELECT count(*) FROM search_query_log WHERE user_hash = :h", theirs)).isEqualTo(1);
    }

    private long count(String sql) { return count(sql, user); }

    private long count(String sql, Object v) {
        MapSqlParameterSource p = new MapSqlParameterSource("u", user).addValue("o", v).addValue("h", v);
        Long n = jdbc.queryForObject(sql, p, Long.class);
        return n == null ? 0 : n;
    }

    private static Message msg(UUID u, String phase, int attempt) {
        return new Message(("{\"userId\":\"" + u + "\",\"phase\":\"" + phase + "\",\"attempt\":" + attempt + "}").getBytes(StandardCharsets.UTF_8));
    }
}
