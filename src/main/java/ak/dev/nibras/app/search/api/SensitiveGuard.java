package ak.dev.nibras.app.search.api;

import ak.dev.nibras.app.search.SearchProperties;
import ak.dev.nibras.app.search.text.QueryAnalyzer;
import ak.dev.nibras.app.search.text.TextNormalizer;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.*;

/**
 * Sensitive-query mechanism (spec §6): matching terms get a support card above the results, are removed from suggestions and
 * trending, and trigger stricter safety filters. The list is EMPTY by default — which terms, and the wording of the support
 * resources, are an owner decision to be made with qualified advice. Terms come from configuration and the
 * {@code search_sensitive_terms} table (admin-editable), matched on strict-normalized tokens so spelling variants match.
 */
@Component
public class SensitiveGuard {

    private final SearchProperties props;
    private final NamedParameterJdbcTemplate jdbc;
    private volatile Map<String, String> cache = Map.of();
    private volatile long loadedAt;

    public SensitiveGuard(SearchProperties props, NamedParameterJdbcTemplate jdbc) { this.props = props; this.jdbc = jdbc; }

    private Map<String, String> terms() {
        if (System.currentTimeMillis() - loadedAt < 60_000) return cache;
        Map<String, String> m = new HashMap<>();
        for (String t : props.getSensitive().getTerms()) m.put(TextNormalizer.strict(t), "support.default");
        try {
            jdbc.query("SELECT term_key, support_key FROM search_sensitive_terms", rs -> { m.put(TextNormalizer.strict(rs.getString(1)), rs.getString(2)); });
        } catch (Exception ignored) { /* table optional */ }
        cache = m; loadedAt = System.currentTimeMillis();
        return m;
    }

    public void invalidate() { loadedAt = 0; }

    /** The support-card key for the query, or empty. A term matches as a whole token or as a whole phrase. */
    public Optional<String> supportKeyFor(QueryAnalyzer.Analysis a) {
        Map<String, String> t = terms();
        if (t.isEmpty()) return Optional.empty();
        for (String tok : a.allStrictTokens()) if (t.containsKey(tok)) return Optional.of(t.get(tok));
        for (String phrase : t.keySet()) if (phrase.contains(" ") && a.strict().contains(phrase)) return Optional.of(t.get(phrase));
        return Optional.empty();
    }

    // ── admin view of the list ──────────────────────────────────────────────

    /** One saved term. {@code source}: CONFIG (application.yaml, read-only here) or ADMIN (the table). */
    public record Term(String term, String supportKey, String source, java.time.Instant createdAt) { }

    /** Every term in effect, config first, for the admin list. */
    public List<Term> list() {
        List<Term> out = new ArrayList<>();
        for (String t : props.getSensitive().getTerms()) out.add(new Term(TextNormalizer.strict(t), "support.default", "CONFIG", null));
        try {
            jdbc.query("SELECT term_key, support_key, created_at FROM search_sensitive_terms ORDER BY term_key", rs -> {
                java.sql.Timestamp ts = rs.getTimestamp(3);
                out.add(new Term(rs.getString(1), rs.getString(2), "ADMIN", ts == null ? null : ts.toInstant()));
            });
        } catch (Exception ignored) { /* table optional */ }
        return out;
    }

    // ── support-card wording (owner text, per language; EMPTY by default) ──

    public static final List<String> LANGUAGES = List.of("en", "ar", "ckb", "kmr");

    /** The owner's wording of one support card in one language. linkUrl is https:// or tel: only. */
    public record Wording(String title, String body, String linkUrl, String linkLabel) { }

    private volatile Map<String, Map<String, Wording>> wordings = Map.of();
    private volatile long wordingsAt;

    /** key → language → wording, as saved (cached 60 s, invalidated on save). */
    public Map<String, Map<String, Wording>> wordings() {
        if (System.currentTimeMillis() - wordingsAt < 60_000) return wordings;
        Map<String, Map<String, Wording>> m = new TreeMap<>();
        try {
            jdbc.query("SELECT support_key, language, title, body, link_url, link_label FROM search_support_cards ORDER BY support_key, language", rs -> {
                m.computeIfAbsent(rs.getString(1), k -> new LinkedHashMap<>())
                        .put(rs.getString(2), new Wording(rs.getString(3), rs.getString(4), rs.getString(5), rs.getString(6)));
            });
        } catch (Exception ignored) { /* table optional (migration 021) */ }
        wordings = m; wordingsAt = System.currentTimeMillis();
        return m;
    }

    /** The wording for a card in the reader's language, falling back to English, then to any saved language; empty if none. */
    public Optional<Map.Entry<String, Wording>> wordingFor(String supportKey, String language) {
        Map<String, Wording> byLang = wordings().get(supportKey);
        if (byLang == null || byLang.isEmpty()) return Optional.empty();
        String lang = language == null ? "" : language.toLowerCase(Locale.ROOT);
        for (String l : List.of(lang, "en")) if (byLang.containsKey(l)) return Optional.of(Map.entry(l, byLang.get(l)));
        Map.Entry<String, Wording> first = byLang.entrySet().iterator().next();
        return Optional.of(first);
    }

    /**
     * Saves the given languages of one card; a language mapped to null (or to a wording with neither title nor body) is removed.
     * Validated: known languages, title ≤ 120, body ≤ 1000, link https:// or tel: ≤ 300.
     */
    public void saveWording(String supportKey, Map<String, Wording> byLanguage) {
        if (supportKey == null || !supportKey.matches("[a-z0-9._-]{1,64}")) throw SearchMessages.bad("SEARCH_SUPPORT_KEY_INVALID", "Use a key like support.default.");
        for (Map.Entry<String, Wording> e : byLanguage.entrySet()) {
            String lang = e.getKey() == null ? "" : e.getKey().toLowerCase(Locale.ROOT);
            if (!LANGUAGES.contains(lang)) throw SearchMessages.bad("SEARCH_SUPPORT_LANGUAGE_INVALID", "Language must be one of " + LANGUAGES + ".");
            Wording w = e.getValue();
            boolean blank = w == null || ((w.title() == null || w.title().isBlank()) && (w.body() == null || w.body().isBlank()));
            if (blank) {
                jdbc.update("DELETE FROM search_support_cards WHERE support_key = :k AND language = :l", Map.of("k", supportKey, "l", lang));
                continue;
            }
            if (len(w.title()) > 120 || len(w.body()) > 1000 || len(w.linkLabel()) > 80 || len(w.linkUrl()) > 300) {
                throw SearchMessages.bad("SEARCH_SUPPORT_TOO_LONG", "Title ≤ 120, text ≤ 1000, link ≤ 300 characters.");
            }
            if (w.linkUrl() != null && !w.linkUrl().isBlank() && !(w.linkUrl().startsWith("https://") || w.linkUrl().startsWith("tel:"))) {
                throw SearchMessages.bad("SEARCH_SUPPORT_LINK_INVALID", "Links must start with https:// or tel:.");
            }
            jdbc.update("INSERT INTO search_support_cards (support_key, language, title, body, link_url, link_label, updated_at) "
                            + "VALUES (:k, :l, :t, :b, :u, :ul, now()) ON CONFLICT (support_key, language) DO UPDATE SET title = :t, body = :b, "
                            + "link_url = :u, link_label = :ul, updated_at = now()",
                    new org.springframework.jdbc.core.namedparam.MapSqlParameterSource("k", supportKey).addValue("l", lang)
                            .addValue("t", blankToNull(w.title())).addValue("b", blankToNull(w.body()))
                            .addValue("u", blankToNull(w.linkUrl())).addValue("ul", blankToNull(w.linkLabel())));
        }
        wordingsAt = 0;
    }

    private static int len(String s) { return s == null ? 0 : s.length(); }
    private static String blankToNull(String s) { return s == null || s.isBlank() ? null : s.strip(); }

    /** True when a term (suggestion / trending candidate) must be suppressed. */
    public boolean sensitive(String text) {
        Map<String, String> t = terms();
        if (t.isEmpty() || text == null) return false;
        String s = TextNormalizer.strict(text);
        if (t.containsKey(s)) return true;
        for (String tok : s.split(" ")) if (t.containsKey(tok)) return true;
        for (String phrase : t.keySet()) if (phrase.contains(" ") && s.contains(phrase)) return true;
        return false;
    }
}
