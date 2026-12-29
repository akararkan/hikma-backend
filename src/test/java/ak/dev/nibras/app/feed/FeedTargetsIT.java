package ak.dev.nibras.app.feed;

import ak.dev.nibras.app.post.cassandra.repository.PostByIdRepository;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Read-only: the research / question lookups run against the LOCAL database's real schema (skipped without Postgres). */
class FeedTargetsIT {

    @Test void lookupsMatchTheRealSchema() throws Exception {
        NamedParameterJdbcTemplate jdbc;
        try {
            DriverManagerDataSource ds = new DriverManagerDataSource(
                    System.getenv().getOrDefault("TEST_DB_URL", "jdbc:postgresql://localhost:5432/irc"),
                    System.getenv().getOrDefault("DB_USERNAME", "khi"), System.getenv().getOrDefault("DB_PASSWORD", ""));
            ds.getConnection().close();
            jdbc = new NamedParameterJdbcTemplate(ds);
        } catch (Exception e) {
            Assumptions.abort("no local database: " + e.getMessage());
            return;
        }
        PostByIdRepository posts = mock(PostByIdRepository.class);
        when(posts.findById(any())).thenReturn(Optional.empty());
        FeedTargets t = new FeedTargets(posts, jdbc);

        assertThat(t.find(UUID.randomUUID(), null)).isEmpty();   // both SQL statements are valid on the real tables

        List<UUID> r = jdbc.queryForList("SELECT id FROM researches LIMIT 1", Map.of(), UUID.class);
        if (!r.isEmpty()) assertThat(t.find(r.get(0), null)).get().extracting(FeedTargets.Target::type).isEqualTo(FeedTargets.Type.RESEARCH);
        List<UUID> q = jdbc.queryForList("SELECT id FROM questions LIMIT 1", Map.of(), UUID.class);
        if (!q.isEmpty()) assertThat(t.find(q.get(0), null)).get().extracting(FeedTargets.Target::type).isEqualTo(FeedTargets.Type.QUESTION);
    }
}
