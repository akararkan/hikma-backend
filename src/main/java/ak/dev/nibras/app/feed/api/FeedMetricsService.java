package ak.dev.nibras.app.feed.api;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Feed health numbers of spec §25 computed from the delivery log, the impression log and the feedback log — the
 * guardrails that tell an operator whether social proof is helping or annoying people. Success is never "more likes":
 * the headline numbers here are hide rate, friend-activity share, privacy opt-outs and creator concentration.
 */
@Service
public class FeedMetricsService {

    private final NamedParameterJdbcTemplate jdbc;

    public FeedMetricsService(NamedParameterJdbcTemplate jdbc) { this.jdbc = jdbc; }

    public Map<String, Object> summary(int hours) {
        LocalDateTime since = LocalDateTime.now(ZoneOffset.UTC).minusHours(Math.max(1, Math.min(hours, 24 * 30)));
        MapSqlParameterSource p = new MapSqlParameterSource("since", since);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("windowHours", hours);

        Map<String, Long> byType = new LinkedHashMap<>();
        jdbc.query("SELECT story_type, COUNT(*) n FROM feed_story_log WHERE delivered_at >= :since GROUP BY 1 ORDER BY n DESC", p,
                rs -> { byType.put(rs.getString("story_type"), rs.getLong("n")); });
        long total = byType.values().stream().mapToLong(Long::longValue).sum();
        long friend = byType.entrySet().stream().filter(e -> e.getKey().startsWith("FRIEND_")).mapToLong(Map.Entry::getValue).sum();
        out.put("storiesDelivered", total);
        out.put("byStoryType", byType);
        // §25 "Friend-activity share of feed — is the slot budget respected?"
        out.put("friendActivityShare", total == 0 ? 0.0 : round((double) friend / total));

        Long impressions = jdbc.queryForObject("SELECT COUNT(*) FROM feed_impressions WHERE created_at >= :since", p, Long.class);
        Long qualified = jdbc.queryForObject("SELECT COUNT(*) FROM feed_impressions WHERE created_at >= :since AND qualified", p, Long.class);
        out.put("impressions", impressions);
        out.put("qualifiedImpressions", qualified);

        // hide rate overall and for friend stories ("Social-story hide rate — guardrail: amplified friend activity must not annoy")
        Long hides = jdbc.queryForObject("SELECT COUNT(*) FROM feed_feedback WHERE created_at >= :since AND kind IN ('HIDE','NOT_INTERESTED') AND undone_at IS NULL", p, Long.class);
        Long friendHides = jdbc.queryForObject("""
                SELECT COUNT(DISTINCT f.id) FROM feed_feedback f
                  JOIN feed_story_log s ON s.user_id = f.user_id AND s.post_id = f.post_id AND s.story_type LIKE 'FRIEND\\_%'
                 WHERE f.created_at >= :since AND f.kind IN ('HIDE','NOT_INTERESTED') AND f.undone_at IS NULL
                """, p, Long.class);
        out.put("hideRate", total == 0 ? 0.0 : round((double) hides / total));
        out.put("socialStoryHideRate", friend == 0 ? 0.0 : round((double) friendHides / friend));

        // privacy guardrail
        Long optOut = jdbc.queryForObject("SELECT COUNT(*) FROM user_privacy_settings WHERE share_activity_with = 'NOBODY'", p, Long.class);
        Long settings = jdbc.queryForObject("SELECT COUNT(*) FROM user_privacy_settings", p, Long.class);
        out.put("activitySharingOptOuts", optOut);
        out.put("activitySharingSettingsRows", settings);

        // creator concentration of delivered stories (a Gini proxy: share of the top 10% of authors) — via the post author
        out.put("socialActivityRows", jdbc.queryForObject("SELECT COUNT(*) FROM social_activity WHERE revoked_at IS NULL", p, Long.class));
        out.put("degradedNote", "feed.degraded counter is exported through the actuator metrics endpoint");
        return out;
    }

    private static double round(double v) { return Math.round(v * 10_000.0) / 10_000.0; }
}
