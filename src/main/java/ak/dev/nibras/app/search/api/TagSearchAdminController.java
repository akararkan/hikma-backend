package ak.dev.nibras.app.search.api;

import ak.dev.nibras.app.search.SearchProperties;
import ak.dev.nibras.app.search.index.SearchEngine;
import ak.dev.nibras.app.search.index.SearchIndexer;
import ak.dev.nibras.app.search.index.SearchReindexService;
import ak.dev.nibras.app.search.tag.TagAdminService;
import ak.dev.nibras.app.search.tag.TagService;
import ak.dev.nibras.app.user.entity.User;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.util.*;

/**
 * Operator tools for tags and search (spec §11): tag list / status / merge / alias review / descriptions, trending moderation,
 * the quality report, the judged set and the resumable reindex. Under {@code /api/v1/admin/search} so it never collides with the
 * legacy {@code /api/v1/admin/tags/*}. ADMIN only; every tag action is written to {@code tag_admin_audit}.
 */
@RestController
@RequestMapping("/api/v1/admin/search")
@PreAuthorize("hasRole('ADMIN')")
public class TagSearchAdminController {

    private final TagAdminService tagAdmin;
    private final TagService tags;
    private final TrendingService trending;
    private final SearchQualityService quality;
    private final SearchReindexService reindex;
    private final SearchEngine engine;
    private final SearchProperties props;
    private final NamedParameterJdbcTemplate jdbc;
    private final SensitiveGuard sensitive;
    private final SuggestionService suggestions;
    private final PeopleSearch people;
    private final SearchIndexer indexer;

    public TagSearchAdminController(TagAdminService tagAdmin, TagService tags, TrendingService trending, SearchQualityService quality, SearchReindexService reindex,
                                 SearchEngine engine, SearchProperties props, NamedParameterJdbcTemplate jdbc, SensitiveGuard sensitive,
                                 SuggestionService suggestions, PeopleSearch people, SearchIndexer indexer) {
        this.tagAdmin = tagAdmin; this.tags = tags; this.trending = trending; this.quality = quality; this.reindex = reindex; this.engine = engine;
        this.props = props; this.jdbc = jdbc; this.sensitive = sensitive; this.suggestions = suggestions; this.people = people; this.indexer = indexer;
    }

    // ── tags ──
    @GetMapping("/tags")
    public List<Map<String, Object>> list(@RequestParam(required = false) String status, @RequestParam(required = false) String q,
                                          @RequestParam(defaultValue = "0") int page, @RequestParam(defaultValue = "50") int size) {
        return tagAdmin.list(status, q, page, size);
    }

    @PostMapping("/tags/{id}/status")
    public Map<String, Object> status(@PathVariable long id, @RequestBody Map<String, String> body, @AuthenticationPrincipal User admin) {
        tagAdmin.setStatus(id, body.get("status"), admin.getId(), body.get("reason"));
        return Map.of("id", id, "status", body.get("status"));
    }

    @PostMapping("/tags/merge")
    public Map<String, Object> merge(@RequestBody Map<String, Object> body, @AuthenticationPrincipal User admin) {
        int n = tagAdmin.merge(((Number) body.get("fromId")).longValue(), ((Number) body.get("intoId")).longValue(), admin.getId(), (String) body.get("reason"));
        return Map.of("reindexed", n);
    }

    @PatchMapping("/tags/{id}/description")
    public Map<String, Object> description(@PathVariable long id, @RequestBody Map<String, String> description, @AuthenticationPrincipal User admin) {
        tagAdmin.setDescription(id, description, admin.getId());
        return Map.of("id", id);
    }

    @GetMapping("/tags/audit")
    public List<Map<String, Object>> audit(@RequestParam(required = false) Long tagId, @RequestParam(defaultValue = "50") int limit) { return tagAdmin.auditLog(tagId, limit); }

    @GetMapping("/aliases")
    public List<Map<String, Object>> aliases(@RequestParam(defaultValue = "true") boolean pending, @RequestParam(defaultValue = "100") int limit) { return tagAdmin.aliases(pending, limit); }

    @PostMapping("/aliases")
    public Map<String, Object> propose(@RequestBody Map<String, Object> body, @AuthenticationPrincipal User admin) {
        tagAdmin.propose(((Number) body.get("tagId")).longValue(), (String) body.get("alias"), (String) body.getOrDefault("kind", "SYNONYM"), admin.getId(), Boolean.TRUE.equals(body.get("approve")));
        return Map.of("ok", true);
    }

    @PostMapping("/aliases/{alias}/approve")
    public Map<String, Object> approve(@PathVariable String alias, @AuthenticationPrincipal User admin) { return Map.of("approved", tagAdmin.approveAlias(alias, admin.getId())); }

    @DeleteMapping("/aliases/{alias}")
    public Map<String, Object> reject(@PathVariable String alias, @AuthenticationPrincipal User admin) { return Map.of("removed", tagAdmin.rejectAlias(alias, admin.getId())); }

    // ── trending ──
    @GetMapping("/trending")
    public List<Map<String, Object>> trendingHeld() { return trending.held(); }

    /** state: PINNED | SUPPRESSED | AUTO (approve a held candidate) | HELD. */
    @PostMapping("/trending/{tagId}")
    public Map<String, Object> trendingState(@PathVariable long tagId, @RequestBody Map<String, String> body, @AuthenticationPrincipal User admin) {
        trending.setState(tagId, body.get("language"), body.get("state"));
        tagAdmin.audit(tagId, admin.getId(), "PINNED".equals(body.get("state")) ? "PIN" : "UNPIN".equals(body.get("state")) ? "UNPIN" : "TRENDING_" + body.get("state"), Map.of("language", String.valueOf(body.get("language"))));
        return Map.of("tagId", tagId, "state", body.get("state"));
    }

    @PostMapping("/trending/refresh")
    public Map<String, Object> trendingRefresh() { return Map.of("written", trending.refresh()); }

    // ── quality, judgments ──
    @GetMapping("/quality")
    public Map<String, Object> quality(@RequestParam(defaultValue = "7") int days) { return quality.report(days); }

    @GetMapping("/judgments")
    public List<Map<String, Object>> judgments(@RequestParam(defaultValue = "100") int limit) {
        return jdbc.queryForList("SELECT id, query_text, language, content_type, content_id, grade, judged_by, synthetic, created_at FROM search_judgments ORDER BY id DESC LIMIT :n", Map.of("n", Math.min(limit, 500)));
    }

    @PostMapping("/judgments")
    public Map<String, Object> judge(@RequestBody Map<String, Object> body, @AuthenticationPrincipal User admin) {
        int grade = ((Number) body.get("grade")).intValue();
        if (grade < 0 || grade > 3) throw SearchMessages.bad("JUDGMENT_INVALID", "Grade must be 0 to 3.");
        jdbc.update("INSERT INTO search_judgments (query_text, language, content_type, content_id, grade, judged_by, synthetic) VALUES (:q, :l, :t, :c, :g, :j, :s)",
                new MapSqlParameterSource("q", body.get("query")).addValue("l", body.get("language")).addValue("t", body.getOrDefault("contentType", "POST"))
                        .addValue("c", UUID.fromString((String) body.get("contentId"))).addValue("g", grade).addValue("j", admin.getUsername()).addValue("s", Boolean.TRUE.equals(body.get("synthetic"))));
        return Map.of("ok", true);
    }

    // ── index operations ──
    @PostMapping("/reindex")
    public Map<String, Object> startReindex(@RequestParam(defaultValue = "true") boolean fresh) { return Map.of("started", reindex.start(fresh)); }

    @PostMapping("/reindex/pause")
    public Map<String, Object> pauseReindex() { reindex.pause(); return Map.of("pauseRequested", true); }

    @GetMapping("/reindex")
    public Map<String, Object> reindexStatus() { return reindex.status(); }

    @PostMapping("/reconcile")
    public SearchReindexService.Drift reconcile(@RequestParam(defaultValue = "1000") int maxRepairs) { return reindex.reconcile(Math.min(maxRepairs, props.getIndex().getReconcileMaxRepairs())); }

    @PostMapping("/index/{postId}")
    public Map<String, Object> reindexOne(@PathVariable UUID postId) { return Map.of("outcome", indexer.indexPost(postId, true).name()); }

    @PostMapping("/people/refresh")
    public Map<String, Object> refreshPeople() { return Map.of("written", people.refresh(1000)); }

    @PostMapping("/suggestions/refresh")
    public Map<String, Integer> refreshSuggestions() { return suggestions.refresh(); }

    @PostMapping("/sensitive-terms")
    public Map<String, Object> sensitiveTerm(@RequestBody Map<String, String> body) {
        jdbc.update("INSERT INTO search_sensitive_terms (term_key, support_key) VALUES (:t, :s) ON CONFLICT (term_key) DO UPDATE SET support_key = :s",
                Map.of("t", ak.dev.nibras.app.search.text.TextNormalizer.strict(body.get("term")), "s", body.getOrDefault("supportKey", "support.default")));
        sensitive.invalidate();
        return Map.of("ok", true);
    }

    /** Every sensitive term in effect (config + admin-saved) and the support-card wording saved per language. */
    @GetMapping("/sensitive-terms")
    public Map<String, Object> sensitiveTerms() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("terms", sensitive.list());
        m.put("supportCards", sensitive.wordings());
        m.put("languages", SensitiveGuard.LANGUAGES);
        return m;
    }

    @GetMapping("/support-cards")
    public Map<String, Map<String, SensitiveGuard.Wording>> supportCards() { return sensitive.wordings(); }

    /**
     * Saves the owner's wording of one support card: {@code {"en": {"title","body","linkUrl","linkLabel"}, "ckb": {...}}}.
     * A language set to null or to an empty title+body removes that language. Owner text, written with qualified advice.
     */
    @PutMapping("/support-cards/{key}")
    public Map<String, Map<String, SensitiveGuard.Wording>> saveSupportCard(@PathVariable String key, @RequestBody Map<String, SensitiveGuard.Wording> body) {
        sensitive.saveWording(key, body == null ? Map.of() : body);
        return sensitive.wordings();
    }

    @DeleteMapping("/sensitive-terms")
    public Map<String, Object> removeSensitive(@RequestParam String term) {
        int n = jdbc.update("DELETE FROM search_sensitive_terms WHERE term_key = :t", Map.of("t", ak.dev.nibras.app.search.text.TextNormalizer.strict(term)));
        sensitive.invalidate();
        return Map.of("removed", n);
    }

    // ── health & configuration ──
    @GetMapping("/engine-health")
    public Map<String, Object> health() {
        SearchEngine.Health h = engine.health();
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("engine", h.engine()); m.put("up", h.up()); m.put("documents", h.documents()); m.put("trigram", h.trigramAvailable()); m.put("detail", h.detail());
        m.put("tags", jdbc.queryForObject("SELECT count(*) FROM tags", Map.of(), Long.class));
        m.put("pendingAliasReview", jdbc.queryForObject("SELECT count(*) FROM tag_aliases WHERE approved = false", Map.of(), Long.class));
        m.put("reindex", reindex.status());
        return m;
    }

    @GetMapping("/config")
    public Map<String, Object> config() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("enabled", props.isEnabled()); m.put("engine", props.getEngine()); m.put("index", props.getIndex()); m.put("limits", props.getLimits());
        m.put("rankingActiveVersion", props.getRanking().getActiveVersion()); m.put("ranking", props.getRanking().active()); m.put("suggest", props.getSuggest());
        m.put("trending", props.getTrending()); m.put("enrichment", props.getEnrichment()); m.put("tags", props.getTags());
        m.put("note", "Set nibras.search.* (or the environment) to change these. They are starting hypotheses to be tuned on the judged set.");
        return m;
    }
}
