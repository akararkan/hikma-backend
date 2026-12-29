package ak.dev.nibras.app.post.story;

import ak.dev.nibras.app.feed.reels.viewer.ReelMetaStore;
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

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/**
 * The tray's "your story is still uploading" ring reads the Create flow's {@code publish_jobs} table. This runs the REAL query
 * against the local development database inside one transaction that is always rolled back — nothing persists. Skipped when the
 * database or the table is absent.
 */
class StoryTrayLiveProgressIT {

    DataSourceTransactionManager tm;
    TransactionStatus tx;
    NamedParameterJdbcTemplate jdbc;
    StoryPlaybackService svc;
    final UUID me = UUID.randomUUID(), other = UUID.randomUUID();

    @BeforeEach
    void open() {
        try {
            DriverManagerDataSource ds = new DriverManagerDataSource(
                    System.getenv().getOrDefault("TEST_DB_URL", "jdbc:postgresql://localhost:5432/irc"),
                    System.getenv().getOrDefault("DB_USERNAME", "khi"), System.getenv().getOrDefault("DB_PASSWORD", ""));
            ds.getConnection().close();
            tm = new DataSourceTransactionManager(ds);
            jdbc = new NamedParameterJdbcTemplate(ds);
            Integer n = jdbc.getJdbcTemplate().queryForObject(
                    "SELECT count(*) FROM information_schema.tables WHERE table_name = 'publish_jobs'", Integer.class);
            Assumptions.assumeTrue(n != null && n == 1, "publish_jobs (migration 025) not present in this database");
            tx = tm.getTransaction(new DefaultTransactionDefinition());
        } catch (java.sql.SQLException | org.springframework.jdbc.CannotGetJdbcConnectionException e) {
            Assumptions.abort("no local database: " + e.getMessage());
        }
        svc = new StoryPlaybackService(null, null, null, null, null, null, null, null, new StoryTrayCache(), new StoryPlaybackProperties(),
                null, null, null, mock(ReelMetaStore.class), null, jdbc);
    }

    @AfterEach
    void rollBack() {
        if (tx != null) tm.rollback(tx);
    }

    void job(UUID user, String kind, String state, int pct, String key, String createdAt) {
        jdbc.update("INSERT INTO publish_jobs (id, user_id, kind, state, idempotency_key, progress_pct, created_at) VALUES (:id, :u, :k, :s, :key, :p, " + createdAt + ")",
                new MapSqlParameterSource().addValue("id", UUID.randomUUID()).addValue("u", user).addValue("k", kind).addValue("s", state)
                        .addValue("key", key).addValue("p", pct));
    }

    @Test
    void aStoryJobThatIsStillWorkingShowsItsProgress() {
        job(me, "STORY", "UPLOADING", 42, "k1", "now()");
        StoryDtos.LiveProgress p = svc.liveProgress(me);
        assertThat(p).isNotNull();
        assertThat(p.kind()).isEqualTo("STORY");
        assertThat(p.state()).isEqualTo("UPLOADING");
        assertThat(p.progressPct()).isEqualTo(42);
        assertThat(p.jobId()).isNotNull();
    }

    @Test
    void finishedFailedCancelledAndOtherKindsDoNotShow() {
        job(me, "STORY", "PUBLISHED", 100, "k1", "now()");
        job(me, "STORY", "CANCELLED", 10, "k2", "now()");
        job(me, "STORY", "FAILED_FINAL", 10, "k3", "now()");
        job(me, "STORY", "REJECTED", 100, "k4", "now()");
        job(me, "POST", "UPLOADING", 55, "k5", "now()");                          // a post upload is not a story ring
        assertThat(svc.liveProgress(me)).isNull();
    }

    @Test
    void theNewestWorkingJobWinsAndOtherPeopleAreIsolated() {
        job(me, "STORY", "PROCESSING", 90, "old", "now() - interval '5 minutes'");
        job(me, "STORY", "UPLOADING", 10, "new", "now()");
        job(other, "STORY", "UPLOADING", 77, "theirs", "now()");
        assertThat(svc.liveProgress(me).progressPct()).isEqualTo(10);
        assertThat(svc.liveProgress(other).progressPct()).isEqualTo(77);
    }

    @Test
    void aFailedLookupNeverBreaksTheTray() {
        // a user with nothing at all: the query runs and finds no row
        assertThat(svc.liveProgress(UUID.randomUUID())).isNull();
    }
}
