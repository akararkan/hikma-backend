package ak.dev.nibras.app.feed.store;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Learned topic interests ({@code user_topic_scores}): a long-term vector (weeks to months) and a
 * short-term one (hours to days), kept apart so a temporary search never rewrites a user's
 * lasting interests (spec §9).
 */
@Component
public class TopicScoreStore {

    private final NamedParameterJdbcTemplate jdbc;

    public TopicScoreStore(NamedParameterJdbcTemplate jdbc) { this.jdbc = jdbc; }

    public record Score(double longTerm, double shortTerm) {
        public static final Score ZERO = new Score(0, 0);
    }

    /** Add (or subtract) interest. Scores never go below -3 so one bad week cannot bury a topic forever. */
    public void bump(UUID userId, Integer topicId, double longDelta, double shortDelta) {
        if (userId == null || topicId == null) return;
        jdbc.update("""
                INSERT INTO user_topic_scores (user_id, topic_id, long_term, short_term, updated_at)
                VALUES (:u, :t, GREATEST(:ld, -3), GREATEST(:sd, -3), :now)
                ON CONFLICT (user_id, topic_id) DO UPDATE SET
                    long_term = LEAST(GREATEST(user_topic_scores.long_term + :ld, -3), 60),
                    short_term = LEAST(GREATEST(user_topic_scores.short_term + :sd, -3), 30),
                    updated_at = :now
                """, new MapSqlParameterSource("u", userId).addValue("t", topicId).addValue("ld", longDelta)
                .addValue("sd", shortDelta).addValue("now", Db.ts(Instant.now())));
    }

    public Map<Integer, Score> of(UUID userId) {
        Map<Integer, Score> out = new HashMap<>();
        jdbc.query("SELECT topic_id, long_term, short_term FROM user_topic_scores WHERE user_id = :u",
                new MapSqlParameterSource("u", userId),
                rs -> { out.put(rs.getInt("topic_id"), new Score(rs.getDouble("long_term"), rs.getDouble("short_term"))); });
        return out;
    }

    public List<Integer> topTopics(UUID userId, int limit) {
        return jdbc.queryForList("""
                SELECT topic_id FROM user_topic_scores WHERE user_id = :u AND (long_term + 1.5 * short_term) > 0.5
                 ORDER BY (long_term + 1.5 * short_term) DESC LIMIT :lim
                """, new MapSqlParameterSource("u", userId).addValue("lim", limit), Integer.class);
    }

    /** Nightly decay: short-term fades in days, long-term in weeks; dust rows are removed. */
    public int decay(double shortFactor, double longFactor) {
        int n = jdbc.update("UPDATE user_topic_scores SET short_term = short_term * :sf, long_term = long_term * :lf, updated_at = :now",
                new MapSqlParameterSource("sf", shortFactor).addValue("lf", longFactor).addValue("now", Db.ts(Instant.now())));
        jdbc.update("DELETE FROM user_topic_scores WHERE ABS(long_term) < 0.05 AND ABS(short_term) < 0.05",
                new MapSqlParameterSource());
        return n;
    }
}
