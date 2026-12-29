package ak.dev.nibras.app.search.api;

import ak.dev.nibras.app.search.SearchProperties;
import ak.dev.nibras.app.search.api.SearchDtos.TrendingItem;
import ak.dev.nibras.app.search.tag.TagService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.*;

/**
 * Trending tags by VELOCITY (spec §8.4): the growth of distinct authors and posts in the recent window against a longer
 * baseline, as a z-score-like ratio. Guarded against manipulation: minimum distinct authors, a per-account contribution cap,
 * a hold when the recent authors are mostly brand-new accounts, and a moderation gate (only ACTIVE tags, never sensitive terms)
 * before anything is shown. Admins can pin, hide (suppress) or approve a held tag; those states survive recomputation.
 */
@Slf4j
@Service
public class TrendingService {

    private static final List<String> LANGUAGES = List.of("ar", "ckb", "kmr", "en");

    private final NamedParameterJdbcTemplate jdbc;
    private final SearchProperties props;
    private final TagService tags;
    private final SensitiveGuard sensitive;

    public TrendingService(NamedParameterJdbcTemplate jdbc, SearchProperties props, TagService tags, SensitiveGuard sensitive) {
        this.jdbc = jdbc; this.props = props; this.tags = tags; this.sensitive = sensitive;
    }

    /** Recomputes trending for ALL and per language. Returns candidates written. Admin states (PINNED / SUPPRESSED) are never overwritten. */
    public int refresh() {
        int n = 0;
        n += compute("ALL", null);
        for (String l : LANGUAGES) n += compute(l, l);
        // snapshot hourly stats for the admin charts
        jdbc.update("INSERT INTO tag_stats_hourly (tag_id, bucket, region, language, new_posts, distinct_authors) "
                + "SELECT ct.tag_id, date_trunc('hour', now() - interval '1 hour'), 'ALL', 'ALL', count(*), count(DISTINCT sd.author_id) FROM content_tags ct "
                + "JOIN search_documents sd ON sd.content_type = ct.content_type AND sd.content_id = ct.content_id "
                + "WHERE sd.published_at >= date_trunc('hour', now() - interval '1 hour') AND sd.published_at < date_trunc('hour', now()) AND" + ak.dev.nibras.app.user.privacy.PrivateAccountSql.SD_AUTHOR_NOT_PRIVATE + "GROUP BY ct.tag_id "
                + "ON CONFLICT (tag_id, bucket, region, language) DO UPDATE SET new_posts = EXCLUDED.new_posts, distinct_authors = EXCLUDED.distinct_authors", Map.of());
        // stale AUTO rows (no longer trending) are removed; pinned / suppressed ones stay until an admin clears them
        jdbc.update("DELETE FROM trending_tags WHERE state IN ('AUTO','HELD') AND computed_at < now() - interval '1 day'", Map.of());
        return n;
    }

    private int compute(String bucket, String language) {
        SearchProperties.Trending t = props.getTrending();
        int w = t.getWindowHours();
        double windows = Math.max(1.0, t.getBaselineDays() * 24.0 / w);
        MapSqlParameterSource p = new MapSqlParameterSource("w", w).addValue("cap", t.getPerAccountCap()).addValue("base", t.getBaselineDays() * 24)
                .addValue("windows", windows).addValue("minPosts", t.getMinPosts()).addValue("minAuthors", t.getMinAuthors()).addValue("lang", language)
                .addValue("newHours", t.getNewAccountHours());
        String sql = "WITH recent AS (SELECT ct.tag_id, sd.author_id, count(*) c FROM content_tags ct JOIN search_documents sd ON sd.content_type = ct.content_type AND sd.content_id = ct.content_id "
                + "WHERE sd.published_at >= now() - make_interval(hours => :w) AND (:lang::text IS NULL OR sd.language = :lang) AND" + ak.dev.nibras.app.user.privacy.PrivateAccountSql.SD_AUTHOR_NOT_PRIVATE + "GROUP BY ct.tag_id, sd.author_id), "
                + "capped AS (SELECT tag_id, author_id, LEAST(c, :cap) c FROM recent), "
                + "agg AS (SELECT tag_id, sum(c)::int posts, count(*)::int authors FROM capped GROUP BY tag_id), "
                + "base AS (SELECT ct.tag_id, count(*)::float8 / :windows AS mean FROM content_tags ct JOIN search_documents sd ON sd.content_type = ct.content_type AND sd.content_id = ct.content_id "
                + "WHERE sd.published_at >= now() - make_interval(hours => :base) AND sd.published_at < now() - make_interval(hours => :w) AND (:lang::text IS NULL OR sd.language = :lang) AND" + ak.dev.nibras.app.user.privacy.PrivateAccountSql.SD_AUTHOR_NOT_PRIVATE + "GROUP BY ct.tag_id), "
                + "fresh AS (SELECT r.tag_id, count(*) FILTER (WHERE u.created_at >= now() - make_interval(hours => :newHours))::float8 / NULLIF(count(*), 0) AS new_share "
                + "FROM recent r JOIN users u ON u.id = r.author_id GROUP BY r.tag_id) "
                + "SELECT a.tag_id, a.posts, a.authors, COALESCE(b.mean, 0) AS mean, COALESCE(f.new_share, 0) AS new_share FROM agg a LEFT JOIN base b ON b.tag_id = a.tag_id "
                + "LEFT JOIN fresh f ON f.tag_id = a.tag_id JOIN tags tg ON tg.id = a.tag_id WHERE tg.status = 'ACTIVE' AND tg.merged_into IS NULL "
                + "AND a.posts >= :minPosts AND a.authors >= :minAuthors";
        int written = 0;
        for (Map<String, Object> r : jdbc.queryForList(sql, p)) {
            long tagId = ((Number) r.get("tag_id")).longValue();
            int posts = ((Number) r.get("posts")).intValue(), authors = ((Number) r.get("authors")).intValue();
            double mean = ((Number) r.get("mean")).doubleValue(), newShare = ((Number) r.get("new_share")).doubleValue();
            double score = (posts - mean) / Math.sqrt(mean + 1.0);                  // growth over what this tag normally does
            if (score < t.getMinScore()) continue;
            Optional<TagService.TagRow> tag = tags.byId(tagId);
            if (tag.isEmpty() || !tag.get().promotable() || sensitive.sensitive(tag.get().displayName())) continue;
            String state = "AUTO", hold = null;
            if (newShare >= t.getNewAccountShare()) { state = "HELD"; hold = "NEW_ACCOUNT_BURST"; }
            else if (!t.isAutoApprove()) { state = "HELD"; hold = "AWAITING_APPROVAL"; }
            written += jdbc.update("INSERT INTO trending_tags (tag_id, region, language, score, posts_recent, authors_recent, state, hold_reason, computed_at) "
                            + "VALUES (:t, 'ALL', :b, :s, :p, :a, :st, :h, now()) ON CONFLICT (tag_id, region, language) DO UPDATE SET score = EXCLUDED.score, "
                            + "posts_recent = EXCLUDED.posts_recent, authors_recent = EXCLUDED.authors_recent, computed_at = now(), "
                            + "state = CASE WHEN trending_tags.state IN ('PINNED','SUPPRESSED') THEN trending_tags.state ELSE EXCLUDED.state END, "
                            + "hold_reason = CASE WHEN trending_tags.state IN ('PINNED','SUPPRESSED') THEN trending_tags.hold_reason ELSE EXCLUDED.hold_reason END",
                    new MapSqlParameterSource("t", tagId).addValue("b", bucket).addValue("s", score).addValue("p", posts).addValue("a", authors).addValue("st", state).addValue("h", hold));
        }
        return written;
    }

    /** What clients see: PINNED first, then AUTO by score. HELD and SUPPRESSED never appear. */
    public SearchDtos.TrendingResponse trending(String language, int limitIn) {
        String bucket = language == null || language.isBlank() || "all".equalsIgnoreCase(language) ? "ALL" : language.toLowerCase(Locale.ROOT);
        int limit = Math.max(1, Math.min(limitIn <= 0 ? props.getTrending().getLimit() : limitIn, 50));
        List<TrendingItem> out = new ArrayList<>();
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT tt.tag_id, tt.score, tt.state FROM trending_tags tt JOIN tags t ON t.id = tt.tag_id "
                + "WHERE tt.language = :b AND tt.state IN ('AUTO','PINNED') AND t.status = 'ACTIVE' AND t.merged_into IS NULL "
                + "ORDER BY (tt.state = 'PINNED') DESC, tt.score DESC LIMIT :n", new MapSqlParameterSource("b", bucket).addValue("n", limit * 2));
        Map<Long, Long> counts = tags.postCounts(rows.stream().map(r -> ((Number) r.get("tag_id")).longValue()).toList());
        for (Map<String, Object> r : rows) {
            long id = ((Number) r.get("tag_id")).longValue();
            tags.byId(id).ifPresent(tag -> {
                if (sensitive.sensitive(tag.displayName()) || counts.getOrDefault(id, 0L) == 0) return;
                out.add(new TrendingItem("TAG", tag.canonicalKey(), tag.displayName(), counts.get(id), Math.round(((Number) r.get("score")).doubleValue() * 100) / 100.0, "PINNED".equals(r.get("state"))));
            });
            if (out.size() >= limit) break;
        }
        return new SearchDtos.TrendingResponse("ALL", bucket, out, trendingSearches(bucket, 5));
    }

    /** Top searches of the last day with enough distinct users; sensitive and banned queries are suppressed. */
    List<String> trendingSearches(String bucket, int limit) {
        List<String> out = new ArrayList<>();
        MapSqlParameterSource p = new MapSqlParameterSource("since", Timestamp.from(Instant.now().minus(Duration.ofDays(1)))).addValue("k", props.getSuggest().getMinDistinctUsers())
                .addValue("lang", "ALL".equals(bucket) ? null : bucket).addValue("n", limit * 3);
        for (String q : jdbc.queryForList("SELECT query_norm FROM search_query_log WHERE created_at >= :since AND zero_result = false AND user_hash IS NOT NULL AND query_norm NOT LIKE '#%' "
                + "AND (:lang::text IS NULL OR language = :lang) GROUP BY query_norm HAVING count(DISTINCT user_hash) >= :k ORDER BY count(DISTINCT user_hash) DESC LIMIT :n", p, String.class)) {
            if (sensitive.sensitive(q) || tags.isBanned(ak.dev.nibras.app.search.text.TextNormalizer.tagKeys(q.replace(' ', '_')))) continue;
            out.add(q);
            if (out.size() >= limit) break;
        }
        return out;
    }

    // ── admin ──

    public void setState(long tagId, String language, String state) {
        if (!Set.of("PINNED", "SUPPRESSED", "AUTO", "HELD").contains(state)) throw new IllegalArgumentException("bad state");
        String b = language == null ? "ALL" : language;
        int n = jdbc.update("UPDATE trending_tags SET state = :s, hold_reason = NULL WHERE tag_id = :t AND language = :b", new MapSqlParameterSource("s", state).addValue("t", tagId).addValue("b", b));
        if (n == 0 && ("PINNED".equals(state) || "SUPPRESSED".equals(state))) {
            jdbc.update("INSERT INTO trending_tags (tag_id, region, language, score, posts_recent, authors_recent, state) VALUES (:t, 'ALL', :b, 0, 0, 0, :s)",
                    new MapSqlParameterSource("t", tagId).addValue("b", b).addValue("s", state));
        }
    }

    public List<Map<String, Object>> held() {
        return jdbc.queryForList("SELECT tt.tag_id, t.display_name, tt.language, tt.score, tt.posts_recent, tt.authors_recent, tt.state, tt.hold_reason FROM trending_tags tt "
                + "JOIN tags t ON t.id = tt.tag_id WHERE tt.state IN ('HELD','PINNED','SUPPRESSED') ORDER BY tt.computed_at DESC LIMIT 200", Map.of());
    }
}
