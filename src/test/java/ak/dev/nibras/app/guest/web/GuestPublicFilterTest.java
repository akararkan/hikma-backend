package ak.dev.nibras.app.guest.web;

import ak.dev.nibras.app.guest.config.GuestProperties;
import ak.dev.nibras.app.guest.rules.GuestRules.BudgetKind;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

class GuestPublicFilterTest {
    private static String gid() {
        byte[] b = new byte[16];
        new java.security.SecureRandom().nextBytes(b);
        return java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(b);
    }


    private final GuestProperties props = new GuestProperties(true, 100, "pep", "", "", "", "", 3, "", "", "", "", "http://localhost");
    private final GuestPublicFilter filter = new GuestPublicFilter(new GuestFeatureGuard(props),
            new GuestRateLimiter(new MemoryGuestBudgetStore(), "pep"), false);

    private MockHttpServletResponse call(String method, String path, String guestId, String... headers) throws Exception {
        MockHttpServletRequest req = new MockHttpServletRequest(method, path);
        req.setServletPath(path);
        req.setRemoteAddr("198.51.100." + (Math.abs(path.hashCode()) % 200 + 1));
        if (guestId != null) req.addHeader("X-Guest-Id", guestId);
        for (int i = 0; i + 1 < headers.length; i += 2) req.addHeader(headers[i], headers[i + 1]);
        MockHttpServletResponse res = new MockHttpServletResponse();
        filter.doFilter(req, res, new MockFilterChain());
        return res;
    }

    @Test
    void writesAreRefusedWith405AndAllow() throws Exception {
        for (String m : new String[]{"POST", "PUT", "PATCH", "DELETE"}) {
            MockHttpServletResponse r = call(m, "/api/v1/public/reels", gid());
            assertThat(r.getStatus()).as(m).isEqualTo(405);
            assertThat(r.getHeader("Allow")).isEqualTo("GET, HEAD, OPTIONS");
            assertThat(r.getHeader("Cache-Control")).isEqualTo("no-store");
        }
    }

    @Test
    void unknownRouteAndFlagOffGiveTheSameOne404() throws Exception {
        MockHttpServletResponse unknown = call("GET", "/api/v1/public/nothing", gid());
        props.setEnabled(false);
        MockHttpServletResponse off = call("GET", "/api/v1/public/reels", gid());
        props.setEnabled(true);
        assertThat(unknown.getStatus()).isEqualTo(404);
        assertThat(off.getStatus()).isEqualTo(404);
        assertThat(off.getContentAsString()).isEqualTo(unknown.getContentAsString()).isEqualTo("{\"status\":404,\"error\":\"not_found\"}");
        for (String h : new String[]{"Cache-Control", "Vary", "X-Robots-Tag", "Content-Type"}) assertThat(off.getHeader(h)).as(h).isEqualTo(unknown.getHeader(h));
        assertThat(unknown.getHeader("Cache-Control")).isEqualTo("public, max-age=0, s-maxage=30");
        assertThat(unknown.getHeader("Surrogate-Key")).isNull();
    }

    @Test
    void credentialedRequestsGetPrivateNoStoreAnd404StillIdentical() throws Exception {
        MockHttpServletResponse r = call("GET", "/api/v1/public/nothing", gid(), "Authorization", "Bearer stale");
        assertThat(r.getStatus()).isEqualTo(404);
        assertThat(r.getHeader("Cache-Control")).isEqualTo("private, no-store");
        assertThat(r.getHeader("Vary")).contains("Authorization").contains("Cookie");
        assertThat(r.getContentAsString()).isEqualTo("{\"status\":404,\"error\":\"not_found\"}");
    }

    @Test
    void routeKindsMatchTheBrief() {
        assertThat(GuestPublicFilter.kindOf("/reels")).isEqualTo(BudgetKind.PAGE);
        assertThat(GuestPublicFilter.kindOf("/posts")).isEqualTo(BudgetKind.PAGE);
        assertThat(GuestPublicFilter.kindOf("/posts/abc")).isEqualTo(BudgetKind.DETAIL);
        assertThat(GuestPublicFilter.kindOf("/posts/abc/comments")).isEqualTo(BudgetKind.COMMENTS);
        assertThat(GuestPublicFilter.kindOf("/users/popular")).isEqualTo(BudgetKind.PAGE);
        assertThat(GuestPublicFilter.kindOf("/users/someone")).isEqualTo(BudgetKind.DETAIL);
        assertThat(GuestPublicFilter.kindOf("/users/someone/posts")).isEqualTo(BudgetKind.PAGE);
        assertThat(GuestPublicFilter.kindOf("/search/users")).isEqualTo(BudgetKind.SEARCH);
        assertThat(GuestPublicFilter.kindOf("/search/tags")).isEqualTo(BudgetKind.SEARCH);
        assertThat(GuestPublicFilter.kindOf("/tags/trending")).isEqualTo(BudgetKind.PAGE);
        assertThat(GuestPublicFilter.kindOf("/tags/quran")).isEqualTo(BudgetKind.PAGE);
        assertThat(GuestPublicFilter.kindOf("/admin")).isNull();
        assertThat(GuestPublicFilter.kindOf("/posts/a/b/c")).isNull();
    }

    @Test
    void sixtyFirstPageRequestIs429WithRetryAfter() throws Exception {
        String g = gid();
        AtomicInteger chained = new AtomicInteger();
        MockHttpServletResponse last = null;
        for (int i = 0; i < 61; i++) {
            MockHttpServletRequest req = new MockHttpServletRequest("GET", "/api/v1/public/reels");
            req.setServletPath("/api/v1/public/reels");
            req.setRemoteAddr("192.0.2.9");
            req.addHeader("X-Guest-Id", g);
            last = new MockHttpServletResponse();
            filter.doFilter(req, last, (rq, rs) -> chained.incrementAndGet());
        }
        assertThat(chained.get()).isEqualTo(60);
        assertThat(last.getStatus()).isEqualTo(429);
        assertThat(Integer.parseInt(last.getHeader("Retry-After"))).isBetween(1, 60);
    }

    @Test
    void anAnswerNeverSetsACookie() throws Exception {
        MockHttpServletRequest req = new MockHttpServletRequest("GET", "/api/v1/public/reels");
        req.setServletPath("/api/v1/public/reels");
        MockHttpServletResponse res = new MockHttpServletResponse();
        filter.doFilter(req, res, (rq, rs) -> {
            ((jakarta.servlet.http.HttpServletResponse) rs).addCookie(new Cookie("JSESSIONID", "x"));
            ((jakarta.servlet.http.HttpServletResponse) rs).setHeader("Set-Cookie", "a=b");
        });
        assertThat(res.getCookies()).isEmpty();
        assertThat(res.getHeader("Set-Cookie")).isNull();
    }

    @Test
    void otherPathsAreNotTouched() throws Exception {
        MockHttpServletRequest req = new MockHttpServletRequest("POST", "/api/v1/posts");
        req.setServletPath("/api/v1/posts");
        MockHttpServletResponse res = new MockHttpServletResponse();
        AtomicInteger chained = new AtomicInteger();
        filter.doFilter(req, res, (rq, rs) -> chained.incrementAndGet());
        assertThat(chained.get()).isEqualTo(1);
    }

    /** A response that already carries what the CORS filter wrote, as in production. */
    private MockHttpServletResponse callWithCors(String path, String guestId, String origin) throws Exception {
        MockHttpServletRequest req = new MockHttpServletRequest("GET", path);
        req.setServletPath(path);
        req.setRemoteAddr("198.51.100.77");
        if (guestId != null) req.addHeader("X-Guest-Id", guestId);
        MockHttpServletResponse res = new MockHttpServletResponse();
        if (origin != null) {
            req.addHeader("Origin", origin);
            res.addHeader("Vary", "Origin");
            res.setHeader("Access-Control-Allow-Origin", origin);
        }
        filter.doFilter(req, res, new MockFilterChain());
        return res;
    }

    @Test
    void theFilter404KeepsVaryOriginAndAddsAcceptEncoding() throws Exception {
        MockHttpServletResponse withOrigin = callWithCors("/api/v1/public/nothing", gid(), "http://localhost:5173");
        assertThat(withOrigin.getHeaders("Vary")).containsExactly("Origin", "Accept-Encoding");
        assertThat(withOrigin.getHeader("Access-Control-Allow-Origin")).isEqualTo("http://localhost:5173");
        MockHttpServletResponse without = callWithCors("/api/v1/public/nothing", gid(), null);
        assertThat(without.getHeaders("Vary")).containsExactly("Accept-Encoding");
        assertThat(without.getContentAsString()).isEqualTo(withOrigin.getContentAsString());
    }

    @Test
    void theFilter404HasTheSameHeadersAndBodyAsTheControllerNotFound() throws Exception {
        for (String origin : new String[]{null, "http://localhost:5173"}) {
            MockHttpServletResponse f = callWithCors("/api/v1/public/nothing", gid(), origin);
            org.springframework.http.ResponseEntity<byte[]> c = GuestCachePolicy.notFound(false);
            assertThat(f.getHeader("Cache-Control")).isEqualTo(c.getHeaders().getFirst("Cache-Control"));
            assertThat(f.getHeader("X-Robots-Tag")).isEqualTo(c.getHeaders().getFirst("X-Robots-Tag"));
            assertThat(f.getContentType()).isEqualTo(c.getHeaders().getFirst("Content-Type"));
            assertThat(f.getHeaders("Vary")).endsWith(c.getHeaders().getFirst("Vary"));
            assertThat(f.getContentAsByteArray()).isEqualTo(c.getBody());
        }
    }

    @Test
    void theRolloutNotFoundIsByteIdenticalToTheMissingOneAndDoesNotVaryOnTheGuestId() throws Exception {
        props.setRolloutPercent(50);
        try {
            String out = null, in = null;
            while (out == null || in == null) {
                String g = gid();
                if (GuestFeatureGuard.bucket(g) >= 50) out = out == null ? g : out; else in = in == null ? g : in;
            }
            MockHttpServletResponse rolledOut = callWithCors("/api/v1/public/reels", out, "http://localhost:5173");
            MockHttpServletResponse missing = callWithCors("/api/v1/public/nothing", in, "http://localhost:5173");
            MockHttpServletResponse missingOut = callWithCors("/api/v1/public/nothing", out, "http://localhost:5173");
            assertThat(rolledOut.getStatus()).isEqualTo(404);
            for (MockHttpServletResponse other : new MockHttpServletResponse[]{missing, missingOut}) {
                assertThat(other.getStatus()).isEqualTo(404);
                assertThat(other.getContentAsByteArray()).isEqualTo(rolledOut.getContentAsByteArray());
                for (String h : new String[]{"Cache-Control", "X-Robots-Tag", "Content-Type", "Access-Control-Allow-Origin"})
                    assertThat(other.getHeader(h)).as(h).isEqualTo(rolledOut.getHeader(h));
                assertThat(other.getHeaders("Vary")).isEqualTo(rolledOut.getHeaders("Vary"));
            }
            assertThat(String.join(",", rolledOut.getHeaders("Vary"))).doesNotContain("X-Guest-Id");
            assertThat(rolledOut.getHeader("Cache-Control")).as("never a shared answer while the roll-out is partial").contains("no-store");
        } finally {
            props.setRolloutPercent(100);
        }
    }
}
