package ak.dev.nibras.app.search.api;

import ak.dev.nibras.app.search.SearchProperties;
import ak.dev.nibras.app.search.api.SearchDtos.*;
import ak.dev.nibras.app.search.tag.AutoTagService;
import ak.dev.nibras.app.search.tag.TagService;
import ak.dev.nibras.app.search.text.TagExtractor;
import ak.dev.nibras.app.search.text.TextNormalizer;
import ak.dev.nibras.app.user.entity.User;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.util.*;

/**
 * Tags as topics: the tag page, composer suggestions, auto-tags, follow. Shares the {@code /api/v1/tags} base with the legacy
 * Cassandra hashtag controller, which owns {@code /trending}, {@code /search}, {@code /{tag}/usage} and {@code /{tag}/content};
 * the v2 tag content therefore answers {@code /{key}/content} when the request carries {@code v=2}.
 */
@RestController
@RequestMapping("/api/v1/tags")
public class TagPageController {

    private final TagService tags;
    private final SearchService search;
    private final AutoTagService autoTags;
    private final SearchProperties props;
    private final SearchRateLimiter limiter;

    public TagPageController(TagService tags, SearchService search, AutoTagService autoTags, SearchProperties props, SearchRateLimiter limiter) {
        this.tags = tags; this.search = search; this.autoTags = autoTags; this.props = props; this.limiter = limiter;
    }

    /** Tag page header: display name, approved-and-visible post count, description, status, related tags, whether I follow it. */
    @GetMapping("/{key}")
    public Map<String, Object> page(@PathVariable String key, @AuthenticationPrincipal User viewer) {
        TagService.TagRow t = tags.resolveKey(key).orElseThrow(SearchMessages::notFound);
        if (!t.searchable() || tags.isBanned(new TextNormalizer.TagKeys(t.canonicalKey(), t.looseKey(), t.displayName()))) throw SearchMessages.notFound();
        UUID me = viewer == null ? null : viewer.getId();
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("key", t.canonicalKey());
        m.put("displayName", "#" + t.displayName());
        m.put("status", t.status().name());
        m.put("postCount", tags.postCount(t.id()));
        m.put("following", me != null && tags.follows(me, t.id()));
        m.put("followEnabled", props.getTags().isFollowEnabled());
        List<TagRef> related = new ArrayList<>();
        if (t.promotable()) for (TagService.Related r : tags.related(t.id(), props.getTags().getRelatedLimit())) related.add(new TagRef(r.tag().canonicalKey(), "#" + r.tag().displayName(), 0, r.tag().status().name()));
        m.put("relatedTags", related);                 // restricted / pending tags promote nothing
        return m;
    }

    @GetMapping(value = "/{key}/content", params = "v=2")
    public SearchService.TagPage content(@PathVariable String key, @RequestParam(defaultValue = "top") String tab, @RequestParam(required = false) String type,
                                         @RequestParam(required = false) String cursor, @RequestParam(defaultValue = "20") int limit,
                                         @AuthenticationPrincipal User viewer) {
        return search.tagContent(viewer == null ? null : viewer.getId(), key, tab, type, cursor, limit);
    }

    /** Composer: tags by prefix / fuzzy with post counts. */
    @GetMapping("/suggest")
    public List<Map<String, Object>> suggest(@RequestParam String q, @RequestParam(defaultValue = "8") int limit) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (TagService.Suggestion s : tags.suggest(q, limit)) out.add(Map.of("key", s.tag().canonicalKey(), "displayName", "#" + s.tag().displayName(), "postCount", s.postCount(), "status", s.tag().status().name()));
        return out;
    }

    /** Composer: suggestions from the draft caption (and media text once enrichment produced it). */
    @PostMapping("/auto-suggest")
    public Map<String, Object> autoSuggest(@RequestBody Map<String, Object> body, @AuthenticationPrincipal User viewer, jakarta.servlet.http.HttpServletRequest http) {
        UUID me = viewer == null ? null : viewer.getId();
        if (!limiter.allow("autotag", SearchRateLimiter.who(me, http.getRemoteAddr()), 60)) throw SearchMessages.tooMany();
        String caption = body.get("caption") == null ? "" : String.valueOf(body.get("caption"));
        if (caption.length() > 2000) caption = caption.substring(0, 2000);
        return Map.of("suggestions", autoTags.suggest(caption, null, 8), "hint", "specific");
    }

    /** Composer: state warnings (restricted / banned) before posting. */
    @PostMapping("/check")
    public Map<String, Object> check(@RequestBody Map<String, Object> body) {
        List<String> raw = new ArrayList<>();
        Object c = body.get("caption");
        if (c != null) for (TagExtractor.ExtractedTag t : TagExtractor.extract(String.valueOf(c))) raw.add(t.display());
        Object ts = body.get("tags");
        if (ts instanceof List<?> l) for (Object o : l) raw.add(String.valueOf(o));
        Map<String, String> out = new LinkedHashMap<>();
        tags.statusOf(raw).forEach((k, v) -> out.put(k, v.name()));
        return Map.of("tags", out, "count", out.size(), "max", props.getTags().getMaxPerItem());
    }

    @PostMapping("/{key}/follow")
    public Map<String, Object> follow(@PathVariable String key, @AuthenticationPrincipal User viewer) {
        SearchMessages.requireUser(viewer);
        TagService.TagRow t = tags.resolveKey(key).orElseThrow(SearchMessages::notFound);
        boolean changed = tags.follow(SearchMessages.requireUser(viewer), t.id());
        return Map.of("following", props.getTags().isFollowEnabled(), "changed", changed);
    }

    @DeleteMapping("/{key}/follow")
    public Map<String, Object> unfollow(@PathVariable String key, @AuthenticationPrincipal User viewer) {
        SearchMessages.requireUser(viewer);
        TagService.TagRow t = tags.resolveKey(key).orElseThrow(SearchMessages::notFound);
        return Map.of("following", false, "changed", tags.unfollow(SearchMessages.requireUser(viewer), t.id()));
    }
}
