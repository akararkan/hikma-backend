package ak.dev.nibras.app.search.api;

import ak.dev.nibras.app.search.SearchProperties;
import ak.dev.nibras.app.search.api.SearchDtos.*;
import ak.dev.nibras.app.user.entity.User;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.util.*;

/**
 * Universal search, v2 (docs/search/TAG_SEARCH.md). The legacy {@code GET /api/v1/search} (one Elasticsearch fan-out) keeps its
 * path and shape; the new engine answers the SAME path when the request carries {@code v=2}, and always at {@code /api/v1/search/v2}.
 * Everything else here lives at the spec's own paths, which the legacy controller does not use.
 */
@RestController
@RequestMapping("/api/v1/search")
public class SearchController {

    private final SearchService search;
    private final SuggestionService suggestions;
    private final TrendingService trending;
    private final QueryLogService logs;
    private final FeedbackService feedback;
    private final SearchRateLimiter limiter;
    private final SearchProperties props;

    public SearchController(SearchService search, SuggestionService suggestions, TrendingService trending, QueryLogService logs,
                            FeedbackService feedback, SearchRateLimiter limiter, SearchProperties props) {
        this.search = search; this.suggestions = suggestions; this.trending = trending; this.logs = logs; this.feedback = feedback;
        this.limiter = limiter; this.props = props;
    }

    @GetMapping(params = "v=2")
    public SearchResponse searchOnLegacyPath(@RequestParam String q, @RequestParam(required = false) String type, @RequestParam(required = false) String time,
                                             @RequestParam(required = false) String language, @RequestParam(required = false) String sort,
                                             @RequestParam(required = false) String cursor, @RequestParam(required = false) Integer limit,
                                             @RequestParam(defaultValue = "false") boolean explain,
                                             @AuthenticationPrincipal User viewer, HttpServletRequest http) {
        return run(q, type, time, language, sort, cursor, limit, explain, viewer, http);
    }

    @GetMapping("/v2")
    public SearchResponse searchV2(@RequestParam String q, @RequestParam(required = false) String type, @RequestParam(required = false) String time,
                                   @RequestParam(required = false) String language, @RequestParam(required = false) String sort,
                                   @RequestParam(required = false) String cursor, @RequestParam(required = false) Integer limit,
                                   @RequestParam(defaultValue = "false") boolean explain,
                                   @AuthenticationPrincipal User viewer, HttpServletRequest http) {
        return run(q, type, time, language, sort, cursor, limit, explain, viewer, http);
    }

    private SearchResponse run(String q, String type, String time, String language, String sort, String cursor, Integer limit, boolean explain,
                               User viewer, HttpServletRequest http) {
        UUID me = viewer == null ? null : viewer.getId();
        if (!limiter.allow("search", SearchRateLimiter.who(me, http.getRemoteAddr()), props.getLimits().getSearchRatePerMinute())) throw SearchMessages.tooMany();
        return search.search(me, new SearchService.Request(q, type, time, language, sort, cursor, limit, explain));
    }

    @GetMapping("/suggest")
    public SuggestResponse suggest(@RequestParam(defaultValue = "") String q, @RequestParam(required = false) String types,
                                   @RequestParam(required = false) Integer limit, @AuthenticationPrincipal User viewer, HttpServletRequest http) {
        UUID me = viewer == null ? null : viewer.getId();
        if (!limiter.allow("suggest", SearchRateLimiter.who(me, http.getRemoteAddr()), props.getLimits().getSuggestRatePerMinute())) throw SearchMessages.tooMany();
        Set<String> t = new HashSet<>();
        if (types != null) for (String s : types.split(",")) if (!s.isBlank()) t.add(s.trim().toUpperCase(Locale.ROOT));
        return suggestions.suggest(me, q, t, limit == null ? 0 : limit);
    }

    @GetMapping("/trending")
    public TrendingResponse trending(@RequestParam(required = false) String language, @RequestParam(required = false) Integer limit) {
        return trending.trending(language, limit == null ? 0 : limit);
    }

    @GetMapping("/history")
    public List<HistoryItem> history(@AuthenticationPrincipal User viewer, @RequestParam(defaultValue = "20") int limit) {
        return logs.history(SearchMessages.requireUser(viewer), Math.max(1, Math.min(limit, 100)));
    }

    @DeleteMapping("/history")
    public Map<String, Object> clearHistory(@AuthenticationPrincipal User viewer, @RequestParam(required = false) String q) {
        UUID me = SearchMessages.requireUser(viewer);
        if (q != null && !q.isBlank()) return Map.of("deleted", logs.deleteHistoryItem(me, q) ? 1 : 0);
        return Map.of("deleted", logs.clearHistory(me));
    }

    @GetMapping("/settings")
    public Settings settings(@AuthenticationPrincipal User viewer) {
        QueryLogService.Settings s = logs.settingsOf(SearchMessages.requireUser(viewer));
        return new Settings(s.historyEnabled(), s.personalizationEnabled(), s.hiddenFromSearch());
    }

    @PutMapping("/settings")
    public Settings saveSettings(@AuthenticationPrincipal User viewer, @RequestBody Map<String, Boolean> body) {
        if (body == null) throw SearchMessages.bad("SEARCH_SETTINGS_INVALID", "No settings were sent.");
        logs.saveSettings(SearchMessages.requireUser(viewer), body.get("historyEnabled"), body.get("personalizationEnabled"), body.get("hiddenFromSearch"));
        return settings(viewer);
    }

    /** Batched impression / click / dwell events. Rate-limited and validated; invalid events are skipped. */
    @PostMapping("/feedback")
    public Map<String, Object> feedback(@AuthenticationPrincipal User viewer, @RequestBody FeedbackBatch body, HttpServletRequest http) {
        UUID me = viewer == null ? null : viewer.getId();
        if (!limiter.allow("feedback", SearchRateLimiter.who(me, http.getRemoteAddr()), props.getLimits().getFeedbackRatePerMinute())) throw SearchMessages.tooMany();
        if (body == null || body.events() == null || body.events().isEmpty()) throw SearchMessages.bad(SearchMessages.BAD_FEEDBACK, "No events were sent.");
        return Map.of("accepted", feedback.ingest(body.events()));
    }
}
