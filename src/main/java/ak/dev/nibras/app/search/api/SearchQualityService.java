package ak.dev.nibras.app.search.api;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.*;

/** The admin search-quality report (spec §11 {@code /admin/search/quality}): where search fails, and how searchers behave. Aggregates only. */
@Service
public class SearchQualityService {

    private final NamedParameterJdbcTemplate jdbc;

    public SearchQualityService(NamedParameterJdbcTemplate jdbc) { this.jdbc = jdbc; }

    public Map<String, Object> report(int days) {
        Timestamp since = Timestamp.from(Instant.now().minus(Duration.ofDays(Math.max(1, Math.min(days, 90)))));
        MapSqlParameterSource p = new MapSqlParameterSource("s", since);
        Map<String, Object> m = new LinkedHashMap<>();
        Long total = jdbc.queryForObject("SELECT count(*) FROM search_query_log WHERE created_at >= :s", p, Long.class);
        Long zero = jdbc.queryForObject("SELECT count(*) FROM search_query_log WHERE created_at >= :s AND zero_result", p, Long.class);
        m.put("searches", total);
        m.put("zeroResultRate", total == null || total == 0 ? 0 : Math.round(1000.0 * zero / total) / 1000.0);
        m.put("topQueries", jdbc.queryForList("SELECT query_norm AS query, count(*) AS searches, count(DISTINCT user_hash) AS users FROM search_query_log WHERE created_at >= :s "
                + "GROUP BY query_norm ORDER BY count(*) DESC LIMIT 25", p));
        m.put("zeroResultQueries", jdbc.queryForList("SELECT query_norm AS query, language, count(*) AS searches FROM search_query_log WHERE created_at >= :s AND zero_result "
                + "GROUP BY query_norm, language ORDER BY count(*) DESC LIMIT 50", p));
        // reformulation: the same (hashed) user searched again within 60 s with a different query
        Long reform = jdbc.queryForObject("SELECT count(*) FROM (SELECT user_hash, query_norm, created_at, lag(query_norm) OVER w AS prev, lag(created_at) OVER w AS prev_at "
                + "FROM search_query_log WHERE created_at >= :s AND user_hash IS NOT NULL WINDOW w AS (PARTITION BY user_hash ORDER BY created_at)) x "
                + "WHERE prev IS NOT NULL AND prev <> query_norm AND created_at - prev_at < interval '60 seconds'", p, Long.class);
        m.put("reformulationRate", total == null || total == 0 ? 0 : Math.round(1000.0 * (reform == null ? 0 : reform) / total) / 1000.0);
        Map<String, Object> fb = jdbc.queryForMap("SELECT count(*) FILTER (WHERE event = 'IMPRESSION') AS impressions, count(*) FILTER (WHERE event = 'CLICK') AS clicks, "
                + "count(DISTINCT query_log_id) FILTER (WHERE event = 'IMPRESSION') AS queries_with_results, "
                + "count(DISTINCT query_log_id) FILTER (WHERE event = 'CLICK') AS queries_with_clicks, "
                + "avg(position) FILTER (WHERE event = 'CLICK') AS mean_click_position FROM search_feedback WHERE created_at >= :s", p);
        long imp = ((Number) fb.get("impressions")).longValue(), clk = ((Number) fb.get("clicks")).longValue();
        long qr = ((Number) fb.get("queries_with_results")).longValue(), qc = ((Number) fb.get("queries_with_clicks")).longValue();
        m.put("clickThroughRate", imp == 0 ? 0 : Math.round(1000.0 * clk / imp) / 1000.0);
        m.put("abandonmentRate", qr == 0 ? 0 : Math.round(1000.0 * (qr - qc) / qr) / 1000.0);
        m.put("meanClickPosition", fb.get("mean_click_position") == null ? null : Math.round(((Number) fb.get("mean_click_position")).doubleValue() * 100) / 100.0);
        m.put("note", "Aggregates only; raw queries are retention-limited. Rates are meaningful only with real traffic.");
        return m;
    }
}
