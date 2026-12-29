package ak.dev.nibras.app.guest.web;

import ak.dev.nibras.app.guest.config.GuestProperties;
import ak.dev.nibras.app.guest.rules.GuestRules;
import ak.dev.nibras.app.signup.SignupController;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpServletResponseWrapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.Ordered;
import org.springframework.http.HttpHeaders;
import org.springframework.lang.NonNull;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.regex.Pattern;

/**
 * Gate of {@code /api/v1/public/**}: only GET (and HEAD / OPTIONS) is accepted (405 otherwise); a path that is not a known public route, or a switched-off
 * feature, answers the ONE 404; the per-IP and per-guest-id limits are applied (429 with {@code Retry-After}); a request that carries credentials is marked so
 * the answer is {@code private, no-store}; a guest answer never carries a cookie. Runs after the security chain (CORS is done by then; a stale token never reaches
 * the JWT filter on these paths). Nothing here logs an address, a guest id, a search text or a path.
 */
@Component
public class GuestPublicFilter extends OncePerRequestFilter implements Ordered {

    public static final String PREFIX = "/api/v1/public/";

    private final GuestFeatureGuard guard;
    private final GuestRateLimiter limiter;
    private final boolean trustForwardedFor;
    private final GuestProperties props;

    /** Without properties the trusted-renderer scheme is off (tests). */
    public GuestPublicFilter(GuestFeatureGuard guard, GuestRateLimiter limiter, boolean trustForwardedFor) {
        this(guard, limiter, null, trustForwardedFor);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public GuestPublicFilter(GuestFeatureGuard guard, GuestRateLimiter limiter, GuestProperties props,
                             @Value("${app.signup.trust-forwarded-for:false}") boolean trustForwardedFor) {
        this.guard = guard;
        this.limiter = limiter;
        this.props = props;
        this.trustForwardedFor = trustForwardedFor;
    }

    /** The one write on the public prefix (docs/guest/BRIEF.md decision D7). */
    public static final String REPORT_PATH = "/reports";

    /** True when the request carries the configured X-Render-Key (constant-time compare; the feature is off when the key is empty). Never reveals the feature. */
    boolean trustedRenderer(HttpServletRequest req) {
        return isTrustedRenderer(props, req);
    }

    /** Same check for other controllers behind the guest budget (sitemaps). */
    public static boolean isTrustedRenderer(GuestProperties props, HttpServletRequest req) {
        if (props == null) return false;
        String configured = props.renderKey();
        if (configured.isEmpty()) return false;
        String sent = req.getHeader("X-Render-Key");
        if (sent == null || sent.isEmpty() || sent.length() > 512) return false;
        return java.security.MessageDigest.isEqual(sent.getBytes(StandardCharsets.UTF_8), configured.getBytes(StandardCharsets.UTF_8));
    }

    @Override
    public int getOrder() {
        return Ordered.LOWEST_PRECEDENCE - 10;            // after Spring Security's chain (-100) and the request-id filter
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return !request.getServletPath().startsWith(PREFIX);
    }

    // route table of the public API: (pattern, budget kind). Dynamic segments are matched loosely here; each handler validates its own.
    private record Route(Pattern re, GuestRules.BudgetKind kind) { }

    private static final String SEG = "[^/]{1,200}";
    private static final java.util.List<Route> ROUTES = java.util.List.of(
            new Route(Pattern.compile("^/reels$"), GuestRules.BudgetKind.PAGE),
            new Route(Pattern.compile("^/posts$"), GuestRules.BudgetKind.PAGE),
            new Route(Pattern.compile("^/posts/" + SEG + "/comments$"), GuestRules.BudgetKind.COMMENTS),
            new Route(Pattern.compile("^/posts/" + SEG + "$"), GuestRules.BudgetKind.DETAIL),
            new Route(Pattern.compile("^/users/popular$"), GuestRules.BudgetKind.PAGE),
            new Route(Pattern.compile("^/users/" + SEG + "/posts$"), GuestRules.BudgetKind.PAGE),
            new Route(Pattern.compile("^/users/" + SEG + "$"), GuestRules.BudgetKind.DETAIL),
            new Route(Pattern.compile("^/search/(users|tags)$"), GuestRules.BudgetKind.SEARCH),
            new Route(Pattern.compile("^/tags/trending$"), GuestRules.BudgetKind.PAGE),
            new Route(Pattern.compile("^/tags/" + SEG + "$"), GuestRules.BudgetKind.PAGE));

    static GuestRules.BudgetKind kindOf(String pathAfterPrefix) {
        for (Route r : ROUTES) if (r.re().matcher(pathAfterPrefix).matches()) return r.kind();
        return null;
    }

    @Override
    protected void doFilterInternal(@NonNull HttpServletRequest req, @NonNull HttpServletResponse rawRes, @NonNull FilterChain chain)
            throws ServletException, IOException {
        HttpServletResponse res = new NoCookieResponse(rawRes);
        // While the roll-out is partial the answer depends on the guest id (never sent to a CDN as a shared answer): treat every guest answer as private.
        boolean creds = GuestCachePolicy.hasCredentials(req) || guard.partialRollout();
        req.setAttribute(GuestCachePolicy.ATTR_CREDENTIALS, creds);

        String method = req.getMethod();
        String after = req.getServletPath().substring(PREFIX.length() - 1);
        boolean reportPost = method.equals("POST") && after.equals(REPORT_PATH);
        if (reportPost) {
            doReport(req, res, chain);
            return;
        }
        if (!method.equals("GET") && !method.equals("HEAD") && !method.equals("OPTIONS")) {
            res.setStatus(405);
            res.setHeader(HttpHeaders.ALLOW, "GET, HEAD, OPTIONS");
            res.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
            res.setHeader("X-Robots-Tag", "noindex");
            res.setContentType("application/json");
            res.getOutputStream().write("{\"status\":405,\"error\":\"method_not_allowed\"}".getBytes(StandardCharsets.UTF_8));
            return;
        }
        if (method.equals("OPTIONS")) {                      // a preflight that the CORS filter did not answer: nothing to say
            res.setStatus(204);
            return;
        }

        String guestId = req.getHeader("X-Guest-Id");
        String path = req.getServletPath().substring(PREFIX.length() - 1);
        GuestRules.BudgetKind kind = kindOf(path);
        if (kind == null || !guard.allowed(guestId)) {
            writeNotFound(res, creds);
            return;
        }
        GuestRateLimiter.Outcome o = trustedRenderer(req)
                ? limiter.checkRender(props.renderKey())                       // the renderer: its own 600/min bucket instead of the per-IP limits
                : limiter.check(kind, SignupController.clientIp(req, trustForwardedFor), guestId);
        if (!o.allowed()) {
            write429(res, o);
            return;
        }
        chain.doFilter(req, res);
    }

    /**
     * POST /reports: not subject to the feature switch or the roll-out (the report form is a store-compliance feature and must keep working
     * while guest browsing is off); limited per IP hash and per valid guest id ({@code REPORT}); the answer is never cached.
     */
    private void doReport(HttpServletRequest req, HttpServletResponse res, FilterChain chain) throws ServletException, IOException {
        GuestRateLimiter.Outcome o = limiter.check(GuestRules.BudgetKind.REPORT, SignupController.clientIp(req, trustForwardedFor), req.getHeader("X-Guest-Id"));
        if (!o.allowed()) {
            write429(res, o);
            return;
        }
        chain.doFilter(req, res);
    }

    public static void write429(HttpServletResponse res, GuestRateLimiter.Outcome o) throws IOException {
        res.setStatus(429);
        res.setHeader(HttpHeaders.RETRY_AFTER, Long.toString(Math.max(1, o.retryAfterSeconds())));
        res.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
        res.setHeader("X-Robots-Tag", "noindex");
        res.setContentType("application/json");
        res.getOutputStream().write("{\"status\":429,\"error\":\"rate_limited\"}".getBytes(StandardCharsets.UTF_8));
    }

    static void writeNotFound(HttpServletResponse res, boolean creds) throws IOException {
        res.setStatus(404);
        // Vary is ADDED (the CORS filter already set Vary: Origin); everything else is set. Same headers as the controller's 404 for a hidden item.
        GuestCachePolicy.notFoundHeaders(creds).forEach((k, v) -> {
            if (HttpHeaders.VARY.equalsIgnoreCase(k)) v.forEach(x -> res.addHeader(k, x));
            else res.setHeader(k, String.join(", ", v));
        });
        res.getOutputStream().write(GuestCachePolicy.NOT_FOUND_BODY);
    }

    /** A guest answer never sets a cookie. */
    private static final class NoCookieResponse extends HttpServletResponseWrapper {
        NoCookieResponse(HttpServletResponse r) { super(r); }

        @Override public void addCookie(Cookie cookie) { /* dropped */ }

        @Override public void setHeader(String name, String value) {
            if (!"Set-Cookie".equalsIgnoreCase(name)) super.setHeader(name, value);
        }

        @Override public void addHeader(String name, String value) {
            if (!"Set-Cookie".equalsIgnoreCase(name)) super.addHeader(name, value);
        }
    }
}
