package ak.dev.nibras.app.feed.store;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.core.namedparam.SqlParameterSource;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** {@code feed_impressions} (qualified, idempotent by event id) and {@code feed_story_log} (what was delivered and why). */
@Component
public class FeedLogStore {

    private final NamedParameterJdbcTemplate jdbc;

    public FeedLogStore(NamedParameterJdbcTemplate jdbc) { this.jdbc = jdbc; }

    public record Impression(String eventId, UUID userId, UUID postId, String requestId, String surface,
                             int position, int visibleMs, int visiblePct, boolean qualified, Instant at) { }

    /** @return true when the impression is new (false = a replay of an event already stored). */
    public boolean addImpression(Impression i) {
        return jdbc.update("""
                INSERT INTO feed_impressions (event_id, user_id, post_id, request_id, surface, position,
                    visible_ms, visible_pct, qualified, created_at)
                VALUES (:e, :u, :p, :r, :s, :pos, :ms, :pct, :q, :at) ON CONFLICT (event_id) DO NOTHING
                """, new MapSqlParameterSource("e", i.eventId()).addValue("u", i.userId()).addValue("p", i.postId())
                .addValue("r", i.requestId()).addValue("s", i.surface()).addValue("pos", i.position())
                .addValue("ms", i.visibleMs()).addValue("pct", i.visiblePct()).addValue("q", i.qualified())
                .addValue("at", Db.ts(i.at() == null ? Instant.now() : i.at()))) > 0;
    }

    /** Batched insert; {@code result[i]} is true when event i was new (false = already stored). */
    public boolean[] addImpressions(List<Impression> batch) {
        if (batch.isEmpty()) return new boolean[0];
        SqlParameterSource[] ps = batch.stream().map(i -> new MapSqlParameterSource("e", i.eventId()).addValue("u", i.userId())
                .addValue("p", i.postId()).addValue("r", i.requestId()).addValue("s", i.surface()).addValue("pos", i.position())
                .addValue("ms", i.visibleMs()).addValue("pct", i.visiblePct()).addValue("q", i.qualified())
                .addValue("at", Db.ts(i.at() == null ? Instant.now() : i.at()))).toArray(SqlParameterSource[]::new);
        int[] n = jdbc.batchUpdate("""
                INSERT INTO feed_impressions (event_id, user_id, post_id, request_id, surface, position,
                    visible_ms, visible_pct, qualified, created_at)
                VALUES (:e, :u, :p, :r, :s, :pos, :ms, :pct, :q, :at) ON CONFLICT (event_id) DO NOTHING
                """, ps);
        boolean[] out = new boolean[n.length];
        for (int i = 0; i < n.length; i++) out[i] = n[i] > 0 || n[i] == java.sql.Statement.SUCCESS_NO_INFO;
        return out;
    }

    /** Retention (§23): raw events are deleted on a schedule, aggregates stay. */
    public int purgeBefore(Instant impressionsBefore, Instant storyLogBefore) {
        int a = jdbc.update("DELETE FROM feed_impressions WHERE created_at < :t", new MapSqlParameterSource("t", Db.ts(impressionsBefore)));
        int b = jdbc.update("DELETE FROM feed_story_log WHERE delivered_at < :t", new MapSqlParameterSource("t", Db.ts(storyLogBefore)));
        return a + b;
    }

    public record StoryLog(String requestId, String sessionId, UUID userId, UUID postId, String surface,
                           String storyType, String reasonCodes, int rank, double score, String modelVersion) { }

    public void logStories(List<StoryLog> rows) {
        if (rows == null || rows.isEmpty()) return;
        SqlParameterSource[] batch = rows.stream().map(r -> new MapSqlParameterSource()
                .addValue("id", UUID.randomUUID()).addValue("req", r.requestId()).addValue("sess", r.sessionId())
                .addValue("u", r.userId()).addValue("p", r.postId()).addValue("surf", r.surface())
                .addValue("type", r.storyType()).addValue("reasons", trim(r.reasonCodes(), 200))
                .addValue("rank", r.rank()).addValue("score", r.score()).addValue("model", r.modelVersion())
                .addValue("at", Db.ts(Instant.now()))).toArray(SqlParameterSource[]::new);
        jdbc.batchUpdate("""
                INSERT INTO feed_story_log (id, request_id, session_id, user_id, post_id, surface, story_type,
                    reason_codes, rank, score, model_version, delivered_at)
                VALUES (:id, :req, :sess, :u, :p, :surf, :type, :reasons, :rank, :score, :model, :at)
                """, batch);
    }

    /** The reason codes of the latest delivery of a post to a viewer — drives "Why am I seeing this?". */
    public java.util.Optional<StoryLog> latestFor(UUID userId, UUID postId) {
        List<StoryLog> l = jdbc.query("""
                SELECT * FROM feed_story_log WHERE user_id = :u AND post_id = :p ORDER BY delivered_at DESC LIMIT 1
                """, new MapSqlParameterSource("u", userId).addValue("p", postId),
                (rs, i) -> new StoryLog(rs.getString("request_id"), rs.getString("session_id"), userId, postId,
                        rs.getString("surface"), rs.getString("story_type"), rs.getString("reason_codes"),
                        rs.getInt("rank"), rs.getDouble("score"), rs.getString("model_version")));
        return l.isEmpty() ? java.util.Optional.empty() : java.util.Optional.of(l.get(0));
    }

    private static String trim(String s, int n) { return s == null ? null : (s.length() <= n ? s : s.substring(0, n)); }
}
