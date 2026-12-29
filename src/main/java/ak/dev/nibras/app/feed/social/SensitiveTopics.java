package ak.dev.nibras.app.feed.social;

import ak.dev.nibras.app.feed.config.FeedProperties;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.HashSet;
import java.util.Set;

/**
 * Sensitive-topic suppression (spec §3.4). Nibras is a research and faith-adjacent community,
 * so engagement can reveal personal beliefs. A policy-defined list of topic classes (sectarian or
 * theological disputes, politics, health, …) never produces a "your friend liked this" header,
 * even when the actor allows sharing. The comment itself stays in the thread; only the
 * amplification is withheld. The list is configuration ({@code app.feed.social.sensitive-topic-*});
 * topic slugs are resolved to ids and cached for a few minutes.
 */
@Component
public class SensitiveTopics {

    private static final long TTL_MS = 5 * 60_000L;

    private final FeedProperties props;
    private final NamedParameterJdbcTemplate jdbc;
    private volatile Set<Integer> cached = Set.of();
    private volatile long loadedAt;

    public SensitiveTopics(FeedProperties props, NamedParameterJdbcTemplate jdbc) {
        this.props = props; this.jdbc = jdbc;
    }

    public boolean isSensitive(Integer topicId) {
        return topicId != null && ids().contains(topicId);
    }

    private Set<Integer> ids() {
        long now = System.currentTimeMillis();
        if (now - loadedAt < TTL_MS) return cached;
        Set<Integer> out = new HashSet<>(props.getSocial().getSensitiveTopicIds());
        var slugs = props.getSocial().getSensitiveTopicSlugs();
        if (slugs != null && !slugs.isEmpty()) {
            try {
                // a sensitive parent topic covers its whole subtree
                out.addAll(jdbc.queryForList("""
                        WITH RECURSIVE tree AS (
                            SELECT id FROM topics WHERE slug = ANY(:slugs)
                            UNION ALL SELECT t.id FROM topics t JOIN tree ON t.parent_id = tree.id)
                        SELECT id FROM tree
                        """, new MapSqlParameterSource("slugs", slugs.toArray(String[]::new)), Integer.class));
            } catch (Exception ignored) { /* keep what the config gave us */ }
        }
        cached = out;
        loadedAt = now;
        return out;
    }
}
