package ak.dev.nibras.app.search.api;

import ak.dev.nibras.app.search.SearchProperties;
import ak.dev.nibras.app.search.text.QueryAnalyzer;
import ak.dev.nibras.app.search.text.TextNormalizer;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.*;

/**
 * Query data is personal data (spec rule 7, §13): minimized, anonymized, retention-limited and under the user's control.
 *
 * <ul>
 *   <li>The query log stores the NORMALIZED query and a salted, ROTATING hash of the user — never the raw user id; after a
 *       rotation the same user hashes differently, so long-term profiling from the log is not possible.</li>
 *   <li>History per user is viewable, clearable and can be switched off; switching it off also stops the query log row from
 *       carrying a user hash.</li>
 *   <li>Raw queries are never written to application logs (this class never logs them).</li>
 * </ul>
 */
@Service
public class QueryLogService {

    private final NamedParameterJdbcTemplate jdbc;
    private final SearchProperties props;
    private final byte[] secret;

    public QueryLogService(NamedParameterJdbcTemplate jdbc, SearchProperties props) {
        this.jdbc = jdbc; this.props = props;
        String s = props.getPrivacy().getHashSecret();
        if (s == null || s.isBlank()) { byte[] b = new byte[32]; new SecureRandom().nextBytes(b); this.secret = b; }
        else this.secret = s.getBytes(StandardCharsets.UTF_8);
    }

    public record Settings(boolean historyEnabled, boolean personalizationEnabled, boolean hiddenFromSearch) {
        public static final Settings DEFAULT = new Settings(true, true, false);
    }

    public Settings settingsOf(UUID user) {
        if (user == null) return new Settings(false, false, false);
        return jdbc.query("SELECT history_enabled, personalization_enabled, hidden_from_search FROM user_search_settings WHERE user_id = :u",
                Map.of("u", user), rs -> rs.next() ? new Settings(rs.getBoolean(1), rs.getBoolean(2), rs.getBoolean(3)) : Settings.DEFAULT);
    }

    public void saveSettings(UUID user, Boolean history, Boolean personalization, Boolean hidden) {
        Settings cur = settingsOf(user);
        jdbc.update("INSERT INTO user_search_settings (user_id, history_enabled, personalization_enabled, hidden_from_search, updated_at) VALUES (:u, :h, :p, :x, now()) "
                        + "ON CONFLICT (user_id) DO UPDATE SET history_enabled = :h, personalization_enabled = :p, hidden_from_search = :x, updated_at = now()",
                new MapSqlParameterSource("u", user).addValue("h", history != null ? history : cur.historyEnabled())
                        .addValue("p", personalization != null ? personalization : cur.personalizationEnabled())
                        .addValue("x", hidden != null ? hidden : cur.hiddenFromSearch()));
        // turning history off deletes what is there: "disable" must mean the data stops existing, not just stops growing
        if (Boolean.FALSE.equals(history)) clearHistory(user);
        // opting out of search takes effect NOW: the person disappears from people search and their documents leave the index
        // (they come back at the next reindex / reconciliation after the setting is switched off again)
        if (Boolean.TRUE.equals(hidden)) {
            jdbc.update("DELETE FROM search_documents WHERE author_id = :u", Map.of("u", user));
            jdbc.update("UPDATE search_people SET searchable = false WHERE user_id = :u", Map.of("u", user));
        }
    }

    // ── query log ───────────────────────────────────────────────────────────────

    /** Returns the log row id (the client echoes it in feedback), or null when logging is skipped. */
    public Long log(UUID user, QueryAnalyzer.Analysis a, int resultCount, boolean zero) {
        if (a.strict().isEmpty() && a.tagOperands().isEmpty()) return null;
        String norm = a.strict().isEmpty() ? "#" + String.join(" #", a.tagOperands()) : a.strict();
        if (norm.length() > 200) norm = norm.substring(0, 200);
        boolean hist = user != null && settingsOf(user).historyEnabled();
        MapSqlParameterSource p = new MapSqlParameterSource().addValue("h", hist ? userHash(user) : null).addValue("q", norm)
                .addValue("c", cluster(a)).addValue("l", a.language()).addValue("i", a.intent().name()).addValue("n", resultCount).addValue("z", zero);
        return jdbc.queryForObject("INSERT INTO search_query_log (user_hash, query_norm, query_cluster, language, intent, result_count, zero_result) "
                + "VALUES (:h, :q, :c, :l, :i, :n, :z) RETURNING id", p, Long.class);
    }

    /** Query cluster: sorted loose content tokens — "iftar time" and "Time Iftar" are one cluster; used for feedback aggregation. */
    public static String cluster(QueryAnalyzer.Analysis a) {
        List<String> t = new ArrayList<>(a.looseTokens());
        for (String tag : a.tagOperands()) t.add("#" + TextNormalizer.looseOfStrict(tag).replace("_", ""));
        Collections.sort(t);
        String c = String.join(" ", t);
        return c.length() > 120 ? c.substring(0, 120) : c;
    }

    /** HMAC of the user id under a secret that rotates every {@code hashRotationDays}. */
    /** The current-epoch pseudonym of a user in the query log (never their id). Public for the erasure tests and tooling. */
    public String userHash(UUID user) {
        return userHashAt(user, System.currentTimeMillis() / 86_400_000L / Math.max(1, props.getPrivacy().getHashRotationDays()));
    }

    String userHashAt(UUID user, long epoch) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret, "HmacSHA256"));
            byte[] h = mac.doFinal((epoch + ":" + user).getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < 12; i++) sb.append(String.format("%02x", h[i]));
            return sb.toString();
        } catch (Exception e) { throw new IllegalStateException(e); }
    }

    // ── history ─────────────────────────────────────────────────────────────────

    public void remember(UUID user, String rawQuery) {
        if (user == null || rawQuery == null || rawQuery.isBlank() || !settingsOf(user).historyEnabled()) return;
        String q = rawQuery.strip();
        if (q.length() > props.getLimits().getMaxQueryLength()) q = q.substring(0, props.getLimits().getMaxQueryLength());
        jdbc.update("INSERT INTO user_search_history (user_id, query_text, created_at) VALUES (:u, :q, now()) "
                + "ON CONFLICT (user_id, query_text) DO UPDATE SET created_at = now()", Map.of("u", user, "q", q));
        jdbc.update("DELETE FROM user_search_history WHERE user_id = :u AND query_text NOT IN (SELECT query_text FROM user_search_history WHERE user_id = :u "
                + "ORDER BY created_at DESC LIMIT :n)", new MapSqlParameterSource("u", user).addValue("n", props.getPrivacy().getHistoryMax()));
    }

    public List<SearchDtos.HistoryItem> history(UUID user, int limit) {
        return jdbc.query("SELECT query_text, created_at FROM user_search_history WHERE user_id = :u ORDER BY created_at DESC LIMIT :n",
                new MapSqlParameterSource("u", user).addValue("n", Math.min(limit, props.getPrivacy().getHistoryMax())),
                (rs, i) -> new SearchDtos.HistoryItem(rs.getString(1), rs.getTimestamp(2).toInstant()));
    }

    public int clearHistory(UUID user) {
        return jdbc.update("DELETE FROM user_search_history WHERE user_id = :u", Map.of("u", user));
    }

    public boolean deleteHistoryItem(UUID user, String query) {
        return jdbc.update("DELETE FROM user_search_history WHERE user_id = :u AND query_text = :q", Map.of("u", user, "q", query)) > 0;
    }

    // ── retention ───────────────────────────────────────────────────────────────

    /** Raw query log and feedback beyond the retention window are deleted; aggregates (suggestion_terms, tag stats) remain. */
    public Map<String, Integer> purge() {
        Instant q = Instant.now().minus(java.time.Duration.ofDays(props.getPrivacy().getQueryLogRetentionDays()));
        Instant f = Instant.now().minus(java.time.Duration.ofDays(props.getPrivacy().getFeedbackRetentionDays()));
        int fb = jdbc.update("DELETE FROM search_feedback WHERE created_at < :t", Map.of("t", java.sql.Timestamp.from(f)));
        int ql = jdbc.update("DELETE FROM search_query_log WHERE created_at < :t", Map.of("t", java.sql.Timestamp.from(q)));
        return Map.of("queryLog", ql, "feedback", fb);
    }

    /**
     * Every hash this user can have in the raw query log: one per rotation epoch inside the retention window (rows older than
     * the window are purged anyway). With an empty {@code hash-secret} the secret is per process, so hashes written before
     * the last restart cannot be recomputed — those rows age out with the retention job; documented in ACCOUNT_ERASURE.md.
     */
    List<String> userHashesInRetention(UUID user) {
        long rotation = Math.max(1, props.getPrivacy().getHashRotationDays());
        long nowEpoch = System.currentTimeMillis() / 86_400_000L / rotation;
        long epochs = props.getPrivacy().getQueryLogRetentionDays() / rotation + 2;
        List<String> out = new ArrayList<>();
        for (long e = nowEpoch; e > nowEpoch - epochs && e >= 0; e--) out.add(userHashAt(user, e));
        return out;
    }

    /** Deletes this user's raw query-log rows (and their feedback) that are still linkable to them. Returns rows removed. */
    public int eraseQueryLog(UUID user) {
        List<String> hashes = userHashesInRetention(user);
        if (hashes.isEmpty()) return 0;
        jdbc.update("DELETE FROM search_feedback WHERE query_log_id IN (SELECT id FROM search_query_log WHERE user_hash IN (:h))", Map.of("h", hashes));
        return jdbc.update("DELETE FROM search_query_log WHERE user_hash IN (:h)", Map.of("h", hashes));
    }

    /** Account deletion / erasure: everything this user left behind in search. */
    public void eraseUser(UUID user) {
        eraseQueryLog(user);
        jdbc.update("DELETE FROM user_search_history WHERE user_id = :u", Map.of("u", user));
        jdbc.update("DELETE FROM user_search_settings WHERE user_id = :u", Map.of("u", user));
        jdbc.update("DELETE FROM tag_follows WHERE user_id = :u", Map.of("u", user));
        jdbc.update("DELETE FROM search_people WHERE user_id = :u", Map.of("u", user));
    }
}
