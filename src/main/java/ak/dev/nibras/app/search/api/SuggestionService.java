package ak.dev.nibras.app.search.api;

import ak.dev.nibras.app.search.SearchProperties;
import ak.dev.nibras.app.search.api.SearchDtos.Suggestion;
import ak.dev.nibras.app.search.tag.TagService;
import ak.dev.nibras.app.search.text.LanguageIdentifier;
import ak.dev.nibras.app.search.text.TextNormalizer;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.*;

/**
 * Autocomplete, related searches (spec §8.1–8.2). Sources: tags (prefix, loose, alias), people (handle and name), popular
 * queries (aggregated, k-anonymous) and the viewer's own recent searches. A popular query is suggested only when enough
 * DISTINCT users searched it in the window, and never when it is banned or sensitive, so a suggestion can never expose one
 * person's private search. Tag and query suggestions are cached by language and prefix bucket; people and recent searches are
 * viewer-specific (blocks, history) and computed per request.
 */
@Slf4j
@Service
public class SuggestionService {

    private final NamedParameterJdbcTemplate jdbc;
    private final SearchProperties props;
    private final TagService tags;
    private final PeopleSearch people;
    private final QueryLogService logs;
    private final SensitiveGuard sensitive;
    private final StringRedisTemplate redis;
    private final ObjectMapper mapper;

    public SuggestionService(NamedParameterJdbcTemplate jdbc, SearchProperties props, TagService tags, PeopleSearch people,
                             QueryLogService logs, SensitiveGuard sensitive, StringRedisTemplate redis, ObjectMapper mapper) {
        this.jdbc = jdbc; this.props = props; this.tags = tags; this.people = people; this.logs = logs; this.sensitive = sensitive;
        this.redis = redis; this.mapper = mapper;
    }

    /** Text moderation v2: autocomplete for a LIMITED query is empty. Optional; absent = nothing changes. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private ak.dev.nibras.app.moderation.text.service.TextSearchGate textGate;

    public SearchDtos.SuggestResponse suggest(UUID viewer, String raw, Set<String> types, int limitIn) {
        long t0 = System.nanoTime();
        if (textGate != null && textGate.limited(viewer, raw)) return new SearchDtos.SuggestResponse(raw == null ? "" : raw.strip(), List.of(), millis(t0));
        int limit = Math.max(1, Math.min(limitIn <= 0 ? props.getSuggest().getLimit() : limitIn, 20));
        String q = raw == null ? "" : raw.strip();
        if (q.length() > props.getLimits().getMaxQueryLength()) q = q.substring(0, props.getLimits().getMaxQueryLength());
        String strict = TextNormalizer.strict(q.replaceFirst("^[#@]", "")), loose = TextNormalizer.loose(q.replaceFirst("^[#@]", ""));
        boolean tagOnly = q.startsWith("#"), personOnly = q.startsWith("@");
        boolean wantTag = (types.isEmpty() || types.contains("TAG")) && !personOnly;
        boolean wantPerson = (types.isEmpty() || types.contains("PERSON")) && !tagOnly;
        boolean wantQuery = (types.isEmpty() || types.contains("QUERY")) && !tagOnly && !personOnly;

        List<Suggestion> out = new ArrayList<>();
        String lang = LanguageIdentifier.detect(q).language();

        // recent searches (only the viewer's own; empty prefix → all recent)
        if (viewer != null && (types.isEmpty() || types.contains("RECENT")) && !tagOnly && !personOnly) {
            int n = 0;
            for (SearchDtos.HistoryItem h : logs.history(viewer, 20)) {
                String hs = TextNormalizer.strict(h.query());
                if (strict.isEmpty() || hs.startsWith(strict) || TextNormalizer.loose(h.query()).startsWith(loose)) {
                    out.add(new Suggestion("RECENT", h.query(), null, null, 0, null));
                    if (++n >= props.getSuggest().getRecentLimit()) break;
                }
            }
        }
        if (strict.isEmpty()) return new SearchDtos.SuggestResponse(q, out.stream().limit(limit).toList(), millis(t0));

        // global (cacheable) part
        List<Suggestion> global = cached(strict, loose, lang, wantTag, wantQuery, limit);
        // people (per viewer)
        List<Suggestion> peopleS = new ArrayList<>();
        if (wantPerson && strict.length() >= 2) {
            for (PeopleSearch.Hit h : people.search(strict.contains(" ") ? List.of() : List.of(strict), TextNormalizer.looseTokens(strict), personOnly ? List.of(strict) : List.of(), viewer, 4)) {
                peopleS.add(new Suggestion("PERSON", h.displayName() == null || h.displayName().isBlank() ? h.username() : h.displayName(), h.username(), "@" + h.username(), 0, null));
            }
        }
        // order: tags / queries / people interleaved by their own score (global already scored), people after the first tag
        List<Suggestion> merged = new ArrayList<>(global);
        int at = Math.min(1, merged.size());
        merged.addAll(at, peopleS);
        Set<String> seen = new HashSet<>();
        for (Suggestion s : out) seen.add(s.type() + ":" + s.text());
        for (Suggestion s : merged) if (seen.add(s.type() + ":" + (s.key() != null ? s.key() : s.text()))) out.add(s);
        return new SearchDtos.SuggestResponse(q, out.stream().limit(limit).toList(), millis(t0));
    }

    private List<Suggestion> cached(String strict, String loose, String lang, boolean wantTag, boolean wantQuery, int limit) {
        String key = "search:sug:" + lang + ":" + (wantTag ? "t" : "") + (wantQuery ? "q" : "") + ":" + limit + ":" + strict;
        try {
            String json = redis.opsForValue().get(key);
            if (json != null) return mapper.readValue(json, new TypeReference<List<Suggestion>>() { });
        } catch (Exception ignored) { /* cache is optional */ }
        List<Suggestion> fresh = compute(strict, loose, lang, wantTag, wantQuery, limit);
        try { redis.opsForValue().set(key, mapper.writeValueAsString(fresh), Duration.ofSeconds(props.getSuggest().getCacheSeconds())); } catch (Exception ignored) { }
        return fresh;
    }

    private List<Suggestion> compute(String strict, String loose, String lang, boolean wantTag, boolean wantQuery, int limit) {
        String strictKey = strict.replace(' ', '_'), looseKey = loose.replace(" ", "");
        List<Suggestion> out = new ArrayList<>();
        // precomputed terms: prefix on the strict key, prefix on the loose key, trigram as the typo net
        MapSqlParameterSource p = new MapSqlParameterSource("sp", like(wantTag && !wantQuery ? strictKey : strict) + "%").addValue("lp", like(wantTag && !wantQuery ? looseKey : loose) + "%")
                .addValue("sp2", like(strictKey) + "%").addValue("lp2", like(looseKey) + "%").addValue("s", strict).addValue("lang", lang).addValue("n", limit * 3);
        List<String> kinds = new ArrayList<>();
        if (wantTag) kinds.add("TAG");
        if (wantQuery) kinds.add("QUERY");
        if (kinds.isEmpty()) return out;
        p.addValue("kinds", kinds);
        record Row(String type, String key, String display, double score) { }
        List<Row> rows = jdbc.query("SELECT term_type, term_key, term_display, popularity, "
                        + "(CASE WHEN term_key = :s THEN 1.0 WHEN term_key LIKE :sp OR term_key LIKE :sp2 THEN 0.8 WHEN term_key LIKE :lp OR term_key LIKE :lp2 THEN 0.6 ELSE 0.35 END) AS q, "
                        + "(CASE WHEN language = :lang THEN 0.05 ELSE 0 END) AS lb "
                        + "FROM suggestion_terms WHERE eligible = true AND term_type IN (:kinds) AND (term_key LIKE :sp OR term_key LIKE :sp2 OR term_key LIKE :lp OR term_key LIKE :lp2 "
                        + "OR (length(:s) >= 3 AND term_key % :s)) ORDER BY q DESC, popularity DESC LIMIT :n", p,
                (rs, i) -> new Row(rs.getString(1), rs.getString(2), rs.getString(3),
                        rs.getDouble("q") * (0.6 + 0.4 * Math.min(1.0, Math.log1p(rs.getDouble("popularity")) / 8.0)) + rs.getDouble("lb")));
        rows.sort(Comparator.comparingDouble(Row::score).reversed());
        Set<String> seen = new HashSet<>();
        for (Row r : rows) {
            String dedupe = r.type() + ":" + TextNormalizer.looseOfStrict(r.display().toLowerCase(Locale.ROOT)).replace("_", "");
            if (!seen.add(dedupe)) continue;
            if ("TAG".equals(r.type())) out.add(new Suggestion("TAG", "#" + r.display(), r.key(), null, 0, null));
            else out.add(new Suggestion("QUERY", r.display(), null, null, 0, null));
            if (out.size() >= limit) break;
        }
        return out;
    }

    /** Popular queries that share a word with this one — never sensitive, never banned, only k-anonymous ones (eligible=true). */
    public List<String> related(List<String> strictTokens, String exclude, int limit) {
        if (strictTokens.isEmpty()) return List.of();
        List<String> out = new ArrayList<>();
        for (String t : strictTokens.subList(0, Math.min(3, strictTokens.size()))) {
            for (String s : jdbc.queryForList("SELECT term_display FROM suggestion_terms WHERE term_type = 'QUERY' AND eligible = true AND "
                    + "(term_key LIKE :a OR term_key LIKE :b) AND term_key <> :ex ORDER BY popularity DESC LIMIT :n",
                    new MapSqlParameterSource("a", like(t) + " %").addValue("b", "% " + like(t) + "%").addValue("ex", exclude == null ? "" : exclude).addValue("n", limit), String.class)) {
                if (!out.contains(s) && !sensitive.sensitive(s)) out.add(s);
                if (out.size() >= limit) return out;
            }
        }
        return out;
    }

    // ── precomputed terms (scheduled) ──────────────────────────────────────────

    /** Rebuilds TAG and QUERY terms. Tags: every ACTIVE tag with approved items. Queries: only those with ≥ k distinct users. */
    public Map<String, Integer> refresh() {
        int tagsN = 0, queriesN = 0;
        Map<Long, Long> counts = new HashMap<>();
        jdbc.query("SELECT ct.tag_id, count(*) FROM content_tags ct JOIN search_documents sd ON sd.content_type = ct.content_type AND sd.content_id = ct.content_id GROUP BY ct.tag_id",
                rs -> { counts.put(rs.getLong(1), rs.getLong(2)); });
        List<MapSqlParameterSource> batch = new ArrayList<>();
        for (Map<String, Object> t : jdbc.queryForList("SELECT id, canonical_key, loose_key, display_name, language, status, merged_into FROM tags", Map.of())) {
            long id = ((Number) t.get("id")).longValue();
            long c = counts.getOrDefault(id, 0L);
            boolean eligible = "ACTIVE".equals(t.get("status")) && t.get("merged_into") == null && c > 0 && !sensitive.sensitive((String) t.get("display_name"));
            for (String key : new LinkedHashSet<>(List.of((String) t.get("canonical_key"), (String) t.get("loose_key")))) {
                batch.add(new MapSqlParameterSource("k", key).addValue("d", t.get("display_name")).addValue("l", t.get("language")).addValue("p", (double) c).addValue("e", eligible));
            }
            tagsN++;
        }
        flush("TAG", batch);
        batch = new ArrayList<>();
        Instant since = Instant.now().minus(Duration.ofDays(props.getSuggest().getWindowDays()));
        int k = props.getSuggest().getMinDistinctUsers();
        for (Map<String, Object> q : jdbc.queryForList("SELECT query_norm, language, count(*) AS n, count(DISTINCT user_hash) AS u FROM search_query_log "
                + "WHERE created_at >= :since AND zero_result = false AND user_hash IS NOT NULL GROUP BY query_norm, language HAVING count(DISTINCT user_hash) >= :k",
                new MapSqlParameterSource("since", Timestamp.from(since)).addValue("k", k))) {
            String qn = (String) q.get("query_norm");
            if (qn.startsWith("#")) continue;
            boolean banned = tags.isBanned(TextNormalizer.tagKeys(qn.replace(' ', '_')));
            boolean ok = !banned && !sensitive.sensitive(qn);
            batch.add(new MapSqlParameterSource("k", qn).addValue("d", qn).addValue("l", q.get("language")).addValue("p", ((Number) q.get("n")).doubleValue())
                    .addValue("e", ok).addValue("u", ((Number) q.get("u")).intValue()));
            queriesN++;
        }
        flush("QUERY", batch);
        // queries that no longer meet the k-user threshold stop being suggested
        jdbc.update("UPDATE suggestion_terms SET eligible = false WHERE term_type = 'QUERY' AND updated_at < now() - interval '1 hour'", Map.of());
        return Map.of("tags", tagsN, "queries", queriesN);
    }

    private void flush(String type, List<MapSqlParameterSource> batch) {
        if (batch.isEmpty()) return;
        for (MapSqlParameterSource b : batch) { b.addValue("t", type); if (!b.hasValue("u")) b.addValue("u", 0); }
        jdbc.batchUpdate("INSERT INTO suggestion_terms (term_type, term_key, term_display, language, popularity, distinct_users, eligible, updated_at) VALUES (:t, :k, :d, :l, :p, :u, :e, now()) "
                + "ON CONFLICT (term_type, term_key) DO UPDATE SET term_display = EXCLUDED.term_display, language = EXCLUDED.language, popularity = EXCLUDED.popularity, "
                + "distinct_users = EXCLUDED.distinct_users, eligible = EXCLUDED.eligible, updated_at = now()", batch.toArray(new MapSqlParameterSource[0]));
    }

    private static long millis(long t0) { return (System.nanoTime() - t0) / 1_000_000; }
    private static String like(String s) { return s.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_"); }
}
