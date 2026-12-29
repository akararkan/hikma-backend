package ak.dev.nibras.app.feed.reels.viewer;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.DefaultTransactionDefinition;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The viewer's SQL against the LOCAL development database inside ONE transaction that is always rolled back. When
 * migration 022 is not applied yet its DDL is run inside the same transaction (PostgreSQL DDL is transactional), so
 * nothing persists either way. Skipped without a database.
 */
class ReelMetaStoreIT {

    DataSourceTransactionManager tm;
    TransactionStatus tx;
    NamedParameterJdbcTemplate jdbc;
    ReelMetaStore store;
    final UUID reel = UUID.randomUUID(), author = UUID.randomUUID(), fan = UUID.randomUUID();

    @BeforeEach
    void open() throws Exception {
        DriverManagerDataSource ds = new DriverManagerDataSource(
                System.getenv().getOrDefault("TEST_DB_URL", "jdbc:postgresql://localhost:5432/irc"),
                System.getenv().getOrDefault("DB_USERNAME", "khi"), System.getenv().getOrDefault("DB_PASSWORD", ""));
        try { ds.getConnection().close(); } catch (Exception e) { Assumptions.abort("no local database"); }
        tm = new DataSourceTransactionManager(ds);
        jdbc = new NamedParameterJdbcTemplate(ds);
        tx = tm.getTransaction(new DefaultTransactionDefinition());
        Integer n = jdbc.getJdbcTemplate().queryForObject(
                "SELECT count(*) FROM information_schema.tables WHERE table_name IN ('reel_meta','reel_reposts','user_handle_history')", Integer.class);
        if (n == null || n < 3) {
            String yaml = Files.readString(Path.of("src/main/resources/db/changelog/changes/022-reels-viewer.yaml"));
            for (String block : yaml.split("sql: \\|")) {
                if (!block.contains("CREATE TABLE")) continue;
                String sql = block.substring(0, block.indexOf("rollback:")).replaceAll("(?m)^\\s*-?\\s*$", "");
                for (String stmt : sql.split(";")) if (!stmt.isBlank()) jdbc.getJdbcTemplate().execute(stmt.strip());
            }
        }
        store = new ReelMetaStore(jdbc);
    }

    @AfterEach
    void close() { if (tx != null) tm.rollback(tx); }

    @Test
    void publishedAtIsSetOnceAndNeverMoved() {
        Instant first = Instant.now().minus(3, ChronoUnit.DAYS).truncatedTo(ChronoUnit.MILLIS);
        store.markPublished(reel, author, first);
        store.markPublished(reel, author, Instant.now());                 // a later re-publish / edit
        store.markEdited(reel, author, Instant.now());
        ReelMetaStore.Meta m = store.one(reel).orElseThrow();
        assertThat(m.publishedAt()).isEqualTo(first);
        assertThat(m.editedAt()).isNotNull();
    }

    @Test
    void settingsPinsArchiveAndPinnedCommentRoundTrip() {
        UUID comment = UUID.randomUUID();
        store.updateSettings(reel, author, "https://cdn/c.jpg", true, "FOLLOWERS", false, false, List.of("spam", "scam"));
        store.setPinnedComment(reel, author, comment);
        store.setPinned(reel, author, true);
        store.setArchived(reel, author, true);
        ReelMetaStore.Meta m = store.one(reel).orElseThrow();
        assertThat(m.hideLikeCounts()).isTrue();
        assertThat(m.commentsPolicy()).isEqualTo("FOLLOWERS");
        assertThat(m.shareAllowed()).isFalse();
        assertThat(m.restrictedWords()).containsExactly("spam", "scam");
        assertThat(m.pinnedCommentId()).isEqualTo(comment);
        assertThat(store.pinnedCount(author)).isEqualTo(1);
        assertThat(store.archivedAmong(List.of(reel))).containsExactly(reel);
        assertThat(store.pinnedOf(author)).isEmpty();                     // archived reels are not shown as pinned
        store.setArchived(reel, author, false);
        assertThat(store.pinnedOf(author)).containsExactly(reel);
        // a partial update keeps what it does not mention
        store.updateSettings(reel, author, null, null, null, true, null, null);
        assertThat(store.one(reel).orElseThrow().restrictedWords()).containsExactly("spam", "scam");
    }

    @Test
    void repostsAreIdempotentAndKeepTheOriginalAuthor() {
        assertThat(store.repost(reel, fan, author)).isTrue();
        assertThat(store.repost(reel, fan, author)).isFalse();            // double PUT = one repost
        assertThat(store.repostCounts(List.of(reel))).containsEntry(reel, 1L);
        assertThat(store.repostedBy(fan, List.of(reel))).containsExactly(reel);
        Map<UUID, ReelMetaStore.RepostRow> line = store.latestRepostByAny(List.of(reel), List.of(fan));
        assertThat(line.get(reel).authorId()).isEqualTo(author);
        assertThat(store.unrepost(reel, fan)).isTrue();
        assertThat(store.unrepost(reel, fan)).isFalse();
        assertThat(store.repostCounts(List.of(reel))).doesNotContainKey(reel);
    }

    @Test
    void handleHistoryReservesTheOldHandleForOthersOnly() {
        Instant now = Instant.now();
        store.recordHandleChange(author, "Old.Handle", "new.handle", now, now.plus(30, ChronoUnit.DAYS));
        assertThat(store.lastHandleChange(author)).isPresent();
        assertThat(store.reservedForOther("old.handle", fan, now)).isTrue();
        assertThat(store.reservedForOther("old.handle", author, now)).isFalse();   // the previous owner may take it back
        assertThat(store.reservedForOther("old.handle", fan, now.plus(31, ChronoUnit.DAYS))).isFalse();
    }

    @Test
    void peopleAndHandleLookupsRunAgainstTheRealSchema() {
        assertThat(store.people(List.of(UUID.randomUUID()))).isEmpty();
        assertThat(store.idsByHandle(List.of("no-such-handle-" + UUID.randomUUID()))).isEmpty();
        assertThat(store.followersAmong(author, List.of(fan))).isEmpty();
        store.verifiedHandles();                                           // the query is valid
    }
}
