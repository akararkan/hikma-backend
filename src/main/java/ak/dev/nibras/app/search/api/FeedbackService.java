package ak.dev.nibras.app.search.api;

import ak.dev.nibras.app.search.SearchProperties;
import ak.dev.nibras.app.search.rank.Ranker;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.*;

/**
 * Impressions, clicks and dwell (spec §7.4). Ingest is validated and batched; the ranking bonus is aggregated by QUERY CLUSTER
 * (not raw text, and never per user) and corrected for position bias: a click at position 9 says more than one at position 0.
 */
@Service
public class FeedbackService {

    private static final Set<String> EVENTS = Set.of("IMPRESSION", "CLICK", "WATCH_COMPLETE", "SAVE", "SHARE", "FOLLOW");
    private static final Set<String> TYPES = Set.of("POST", "REEL");

    private final NamedParameterJdbcTemplate jdbc;
    private final SearchProperties props;

    public FeedbackService(NamedParameterJdbcTemplate jdbc, SearchProperties props) { this.jdbc = jdbc; this.props = props; }

    /** @return accepted event count; invalid events are skipped, never fatal. */
    public int ingest(List<SearchDtos.FeedbackEvent> events) {
        if (events == null || events.isEmpty()) return 0;
        List<SearchDtos.FeedbackEvent> use = events.size() > props.getLimits().getFeedbackBatchMax() ? events.subList(0, props.getLimits().getFeedbackBatchMax()) : events;
        List<MapSqlParameterSource> batch = new ArrayList<>();
        for (SearchDtos.FeedbackEvent e : use) {
            if (e == null || e.contentId() == null || e.event() == null) continue;
            String ev = e.event().toUpperCase(Locale.ROOT), type = e.contentType() == null ? "POST" : e.contentType().toUpperCase(Locale.ROOT);
            if (!EVENTS.contains(ev) || !TYPES.contains(type)) continue;
            int pos = e.position() == null ? 0 : Math.max(0, Math.min(e.position(), 200));
            Integer dwell = e.dwellMs() == null ? null : Math.max(0, Math.min(e.dwellMs(), 3_600_000));
            Long qid = parseQuery(e.queryId());
            batch.add(new MapSqlParameterSource("q", qid).addValue("t", type).addValue("c", e.contentId()).addValue("p", pos).addValue("e", ev).addValue("d", dwell));
        }
        if (batch.isEmpty()) return 0;
        // the cluster is copied from the query log row so aggregation never needs the (retention-limited) log
        jdbc.batchUpdate("INSERT INTO search_feedback (query_log_id, query_cluster, content_type, content_id, position, event, dwell_ms) "
                + "VALUES (:q, (SELECT query_cluster FROM search_query_log WHERE id = :q), :t, :c, :p, :e, :d)", batch.toArray(new MapSqlParameterSource[0]));
        return batch.size();
    }

    private static Long parseQuery(String s) { try { return s == null ? null : Long.parseLong(s); } catch (NumberFormatException e) { return null; } }

    /** Position propensity: the chance a result at {@code position} (0-based) was even looked at, relative to position 0. */
    static double propensity(int position) { return Math.log(2) / Math.log(position + 2.0); }

    /** Bonus in [0,1] per item for this query cluster: position-bias-corrected, evidence-smoothed click-through. */
    public Map<UUID, Double> bonus(String cluster, Collection<UUID> ids) {
        if (cluster == null || cluster.isBlank() || ids.isEmpty()) return Map.of();
        Map<UUID, double[]> acc = new HashMap<>();   // [examined impressions, clicks, raw impressions]
        jdbc.query("SELECT content_id, position, event, count(*) AS n FROM search_feedback WHERE query_cluster = :c AND content_id IN (:ids) "
                        + "AND event IN ('IMPRESSION','CLICK','WATCH_COMPLETE') GROUP BY content_id, position, event",
                new MapSqlParameterSource("c", cluster).addValue("ids", ids), rs -> {
                    UUID id = rs.getObject(1, UUID.class);
                    int pos = rs.getInt(2);
                    long n = rs.getLong(4);
                    double[] a = acc.computeIfAbsent(id, k -> new double[3]);
                    if ("IMPRESSION".equals(rs.getString(3))) { a[0] += propensity(pos) * n; a[2] += n; }
                    else a[1] += n;
                });
        double prior = 0.10, strength = 10;
        Map<UUID, Double> out = new HashMap<>();
        for (Map.Entry<UUID, double[]> e : acc.entrySet()) {
            double[] a = e.getValue();
            if (a[2] < props.getRanking().active().getFeedbackMinImpressions()) continue;       // too little evidence: no bonus
            double smoothed = (a[1] + strength * prior) / (a[0] + strength);
            double ratio = smoothed / prior;
            out.put(e.getKey(), Math.max(0, Math.min(1, (ratio - 1) / 2.0)));
        }
        return out;
    }

    /** Impressions / clicks of the last 30 days per item, for the new-content test pool's staging. */
    public Map<UUID, Ranker.SearchStats> statsFor(Collection<UUID> ids) {
        if (ids.isEmpty()) return Map.of();
        Map<UUID, Ranker.SearchStats> out = new HashMap<>();
        jdbc.query("SELECT content_id, count(*) FILTER (WHERE event = 'IMPRESSION'), count(*) FILTER (WHERE event = 'CLICK') FROM search_feedback "
                + "WHERE content_id IN (:ids) GROUP BY content_id", Map.of("ids", ids), rs -> {
            out.put(rs.getObject(1, UUID.class), new Ranker.SearchStats(rs.getLong(2), rs.getLong(3)));
        });
        return out;
    }
}
