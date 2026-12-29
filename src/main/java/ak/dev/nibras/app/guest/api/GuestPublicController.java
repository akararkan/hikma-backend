package ak.dev.nibras.app.guest.api;

import ak.dev.nibras.app.guest.api.GuestDtos.*;
import ak.dev.nibras.app.guest.rules.GuestRules;
import ak.dev.nibras.app.guest.web.GuestCachePolicy;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * The public (guest) read API: {@code GET /api/v1/public/**}, no token, no viewer fields. Method, flag, limits and the cache context are handled by
 * {@code GuestPublicFilter}; every answer here carries the cache headers of docs/guest/BRIEF.md 5.6 and a {@code Surrogate-Key}.
 * Hidden, missing and malformed are ONE answer (see {@code GuestExceptionAdvice}). Exact shapes: docs/guest/API.md.
 */
@RestController
@RequestMapping("/api/v1/public")
public class GuestPublicController {

    private final GuestPublicService svc;

    public GuestPublicController(GuestPublicService svc) {
        this.svc = svc;
    }

    @GetMapping("/reels")
    public ResponseEntity<Page<PostCard>> reels(@RequestParam(required = false) String lang, @RequestParam(required = false) String cursor,
                                                @RequestParam(required = false) Integer limit, HttpServletRequest req) {
        Page<PostCard> p = svc.reels(lang, cursor, limit);
        return GuestCachePolicy.ok(p, GuestRules.Endpoint.REELS_PAGE, req, keys(p.items()));
    }

    @GetMapping("/posts")
    public ResponseEntity<Page<PostCard>> posts(@RequestParam(required = false) String lang, @RequestParam(required = false) String cursor,
                                                @RequestParam(required = false) Integer limit, HttpServletRequest req) {
        Page<PostCard> p = svc.posts(lang, cursor, limit);
        return GuestCachePolicy.ok(p, GuestRules.Endpoint.REELS_PAGE, req, keys(p.items()));
    }

    @GetMapping("/posts/{id}")
    public ResponseEntity<PostCard> post(@PathVariable String id, HttpServletRequest req) {
        PostCard c = svc.post(id);
        return GuestCachePolicy.ok(c, "reel".equals(c.kind()) ? GuestRules.Endpoint.REEL : GuestRules.Endpoint.POST, req, keys(List.of(c)));
    }

    @GetMapping("/posts/{id}/comments")
    public ResponseEntity<Page<Comment>> comments(@PathVariable String id, @RequestParam(required = false) String cursor,
                                                  @RequestParam(required = false) Integer limit, HttpServletRequest req) {
        Page<Comment> p = svc.comments(id, cursor, limit);
        Set<String> k = new LinkedHashSet<>();
        k.add("post:" + id.toLowerCase());
        p.items().forEach(c -> k.add("user:" + c.author().id()));
        return GuestCachePolicy.ok(p, GuestRules.Endpoint.COMMENTS, req, String.join(" ", k));
    }

    @GetMapping("/users/popular")
    public ResponseEntity<Page<PersonItem>> popular(@RequestParam(required = false) String cursor, @RequestParam(required = false) Integer limit,
                                                    HttpServletRequest req) {
        Page<PersonItem> p = svc.popular(cursor, limit);
        return GuestCachePolicy.ok(p, GuestRules.Endpoint.PROFILE_POSTS, req, userKeys(p.items()));
    }

    @GetMapping("/users/{username}")
    public ResponseEntity<ProfileCard> profile(@PathVariable String username, HttpServletRequest req) {
        ProfileCard p = svc.profile(username);
        return GuestCachePolicy.ok(p, GuestRules.Endpoint.PROFILE, req, "user:" + p.id());
    }

    @GetMapping("/users/{username}/posts")
    public ResponseEntity<Page<PostCard>> profilePosts(@PathVariable String username, @RequestParam(required = false) String cursor,
                                                       @RequestParam(required = false) Integer limit, HttpServletRequest req) {
        Page<PostCard> p = svc.profilePosts(username, cursor, limit);
        return GuestCachePolicy.ok(p, GuestRules.Endpoint.PROFILE_POSTS, req, keys(p.items()));
    }

    @GetMapping("/search/users")
    public ResponseEntity<Items<PersonItem>> searchUsers(@RequestParam(required = false) String q, @RequestParam(required = false) Integer limit,
                                                         HttpServletRequest req) {
        Items<PersonItem> r = svc.searchUsers(q, limit);
        return GuestCachePolicy.ok(r, GuestRules.Endpoint.SEARCH, req, userKeys(r.items()));
    }

    @GetMapping("/search/tags")
    public ResponseEntity<Page<TagCount>> searchTags(@RequestParam(required = false) String q, @RequestParam(required = false) Integer limit,
                                                     HttpServletRequest req) {
        return GuestCachePolicy.ok(svc.searchTags(q, limit), GuestRules.Endpoint.SEARCH, req, null);
    }

    /** Matched before {@code /tags/{tag}}: a tag literally named "trending" is not reachable through the page route. */
    @GetMapping("/tags/trending")
    public ResponseEntity<Page<TagCount>> trending(@RequestParam(required = false) Integer limit, HttpServletRequest req) {
        return GuestCachePolicy.ok(svc.trendingTags(limit), GuestRules.Endpoint.TAG, req, null);
    }

    @GetMapping("/tags/{tag}")
    public ResponseEntity<GuestPublicService.TagPage> tag(@PathVariable String tag, @RequestParam(required = false) String cursor,
                                                          @RequestParam(required = false) Integer limit, HttpServletRequest req) {
        GuestPublicService.TagPage p = svc.tag(tag, cursor, limit);
        return GuestCachePolicy.ok(p, GuestRules.Endpoint.TAG, req, keys(p.items()));
    }

    // ───────────── Surrogate-Key ─────────────

    private static String keys(List<PostCard> cards) {
        Set<String> k = new LinkedHashSet<>();
        for (PostCard c : cards) {
            k.add("post:" + c.id());
            k.add("user:" + c.author().id());
        }
        return String.join(" ", k);
    }

    private static String userKeys(List<PersonItem> people) {
        List<String> k = new ArrayList<>();
        for (PersonItem p : people) k.add("user:" + p.id());
        return String.join(" ", k);
    }
}
