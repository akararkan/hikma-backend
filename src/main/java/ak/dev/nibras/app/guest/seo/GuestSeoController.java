package ak.dev.nibras.app.guest.seo;

import ak.dev.nibras.app.guest.api.GuestQueries;
import ak.dev.nibras.app.guest.config.GuestProperties;
import ak.dev.nibras.app.guest.rules.GuestRules;
import ak.dev.nibras.app.guest.web.GuestCachePolicy;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

import java.nio.charset.StandardCharsets;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Sitemaps and robots.txt at the backend root (the web origin proxies them through rewrites). Only what search engines may index:
 * {@code guest_posts.indexable} (visible AND adult owner AND search_indexable AND not noindex) and {@code guest_users.search_indexable} (queries G11, G12).
 * At most 50,000 URLs per file; the index lists the files. Every answer is the one 404 when guest mode is off.
 */
@RestController
public class GuestSeoController {

    public static final int MAX_URLS = 50_000;
    private static final Pattern N = Pattern.compile("^[1-9][0-9]{0,5}$");

    private final GuestQueries q;
    private final GuestProperties props;
    private final ak.dev.nibras.app.guest.web.GuestFeatureGuard guard;

    private final ak.dev.nibras.app.guest.web.GuestRateLimiter limiter;
    private final boolean trustForwardedFor;

    @org.springframework.beans.factory.annotation.Autowired
    public GuestSeoController(GuestQueries q, GuestProperties props, ak.dev.nibras.app.guest.web.GuestFeatureGuard guard,
                              ak.dev.nibras.app.guest.web.GuestRateLimiter limiter,
                              @org.springframework.beans.factory.annotation.Value("${app.signup.trust-forwarded-for:false}") boolean trustForwardedFor) {
        this.q = q; this.props = props; this.guard = guard; this.limiter = limiter; this.trustForwardedFor = trustForwardedFor;
    }

    /**
     * The guest {@code page} budget per IP (no guest id counts: a crawler has none and an id must never raise the limit), checked BEFORE any query,
     * unless the request carries a valid X-Render-Key. Null = go on; otherwise the 429 to send.
     */
    private ResponseEntity<?> overBudget(HttpServletRequest req) {
        ak.dev.nibras.app.guest.web.GuestRateLimiter.Outcome o = ak.dev.nibras.app.guest.web.GuestPublicFilter.isTrustedRenderer(props, req)
                ? limiter.checkRender(props.renderKey())
                : limiter.check(GuestRules.BudgetKind.PAGE, ak.dev.nibras.app.signup.SignupController.clientIp(req, trustForwardedFor), null);
        if (o.allowed()) return null;
        return ResponseEntity.status(429).header(HttpHeaders.RETRY_AFTER, Long.toString(Math.max(1, o.retryAfterSeconds())))
                .header(HttpHeaders.CACHE_CONTROL, "no-store").header("X-Robots-Tag", "noindex").contentType(MediaType.APPLICATION_JSON)
                .body("{\"status\":429,\"error\":\"rate_limited\"}".getBytes(StandardCharsets.UTF_8));
    }

    @GetMapping(value = "/sitemap-index.xml", produces = MediaType.APPLICATION_XML_VALUE)
    public ResponseEntity<?> index(HttpServletRequest req) {
        if (!guard.allowed(req.getHeader("X-Guest-Id"))) return GuestCachePolicy.notFound(false);
        ResponseEntity<?> limited = overBudget(req);
        if (limited != null) return limited;
        String base = props.baseUrl();
        long posts = q.indexablePostCount(), profiles = q.indexableProfileCount();
        StringBuilder sb = new StringBuilder("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<sitemapindex xmlns=\"http://www.sitemaps.org/schemas/sitemap/0.9\">\n");
        for (long i = 1; i <= Math.max(1, shards(posts)); i++) sb.append("<sitemap><loc>").append(base).append("/sitemap-posts-").append(i).append(".xml</loc></sitemap>\n");
        for (long i = 1; i <= Math.max(1, shards(profiles)); i++) sb.append("<sitemap><loc>").append(base).append("/sitemap-profiles-").append(i).append(".xml</loc></sitemap>\n");
        sb.append("</sitemapindex>\n");
        return xml(sb);
    }

    @GetMapping(value = "/sitemap-posts-{n}.xml", produces = MediaType.APPLICATION_XML_VALUE)
    public ResponseEntity<?> posts(@PathVariable String n, HttpServletRequest req) {
        if (!guard.allowed(req.getHeader("X-Guest-Id")) || !N.matcher(n).matches()) return GuestCachePolicy.notFound(false);
        ResponseEntity<?> limited = overBudget(req);
        if (limited != null) return limited;
        long shard = Long.parseLong(n);
        List<GuestQueries.SitemapPost> rows = q.sitemapPosts(MAX_URLS, (shard - 1) * MAX_URLS);
        if (rows.isEmpty() && shard > 1) return GuestCachePolicy.notFound(false);
        String base = props.baseUrl();
        StringBuilder sb = new StringBuilder("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<urlset xmlns=\"http://www.sitemaps.org/schemas/sitemap/0.9\">\n");
        for (GuestQueries.SitemapPost p : rows) {
            sb.append("<url><loc>").append(base).append("REEL".equals(p.kind()) ? "/reels/" : "/p/").append(p.id()).append("</loc>");
            if (p.lastmod() != null) sb.append("<lastmod>").append(p.lastmod().truncatedTo(ChronoUnit.SECONDS)).append("</lastmod>");
            sb.append("</url>\n");
        }
        sb.append("</urlset>\n");
        return xml(sb);
    }

    @GetMapping(value = "/sitemap-profiles-{n}.xml", produces = MediaType.APPLICATION_XML_VALUE)
    public ResponseEntity<?> profiles(@PathVariable String n, HttpServletRequest req) {
        if (!guard.allowed(req.getHeader("X-Guest-Id")) || !N.matcher(n).matches()) return GuestCachePolicy.notFound(false);
        ResponseEntity<?> limited = overBudget(req);
        if (limited != null) return limited;
        long shard = Long.parseLong(n);
        List<GuestQueries.SitemapProfile> rows = q.sitemapProfiles(MAX_URLS, (shard - 1) * MAX_URLS);
        if (rows.isEmpty() && shard > 1) return GuestCachePolicy.notFound(false);
        String base = props.baseUrl();
        StringBuilder sb = new StringBuilder("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<urlset xmlns=\"http://www.sitemaps.org/schemas/sitemap/0.9\">\n");
        for (GuestQueries.SitemapProfile p : rows) {
            if (!GuestRules.isGuestUsername(p.username())) continue;               // the view guarantees it; belt and braces for XML safety
            sb.append("<url><loc>").append(base).append("/u/").append(p.username()).append("</loc></url>\n");
        }
        sb.append("</urlset>\n");
        return xml(sb);
    }

    @GetMapping(value = "/robots.txt", produces = MediaType.TEXT_PLAIN_VALUE)
    public ResponseEntity<String> robots() {
        String body = String.join("\n",
                "User-agent: *",
                "Allow: /reels",
                "Allow: /p",
                "Allow: /u",
                "Allow: /shop",
                "Allow: /tags",
                "Allow: /store",
                "Disallow: /api/v1",
                "Disallow: /v1",
                "Disallow: /u/*/followers",
                "Disallow: /u/*/following",
                "Disallow: /activity",
                "Disallow: /notifications",
                "Disallow: /chats",
                "Disallow: /me",
                "Disallow: /create",
                "Disallow: /settings",
                "Disallow: /saved",
                "Disallow: /cart",
                "",
                "Sitemap: " + props.baseUrl() + "/sitemap-index.xml", "");
        return ResponseEntity.ok().header(HttpHeaders.CACHE_CONTROL, GuestRules.cachePolicy(GuestRules.Endpoint.SITEMAP, false).cacheControl())
                .contentType(new MediaType("text", "plain", StandardCharsets.UTF_8)).body(body);
    }

    private static long shards(long count) { return (count + MAX_URLS - 1) / MAX_URLS; }

    private static ResponseEntity<byte[]> xml(StringBuilder sb) {
        GuestRules.CachePolicy c = GuestRules.cachePolicy(GuestRules.Endpoint.SITEMAP, false);
        return ResponseEntity.ok().header(HttpHeaders.CACHE_CONTROL, c.cacheControl()).header(HttpHeaders.VARY, c.vary())
                .contentType(MediaType.APPLICATION_XML).body(sb.toString().getBytes(StandardCharsets.UTF_8));
    }
}
