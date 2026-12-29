package ak.dev.nibras.app.guest.seo;

import ak.dev.nibras.app.guest.api.GuestQueries;
import ak.dev.nibras.app.guest.config.GuestProperties;
import ak.dev.nibras.app.guest.web.GuestFeatureGuard;
import ak.dev.nibras.app.guest.web.GuestRateLimiter;
import ak.dev.nibras.app.guest.web.MemoryGuestBudgetStore;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** The sitemaps are under the guest page budget per IP; a valid render key bypasses it (its own bucket); the cache header stays one hour. */
class GuestSeoBudgetTest {

    private final GuestProperties props = new GuestProperties(true, 100, "pep", "", "", "", "", 3, "", "", "", "", "http://localhost");
    private final GuestQueries q = mock(GuestQueries.class);
    private final GuestSeoController c = new GuestSeoController(q, props, new GuestFeatureGuard(props),
            new GuestRateLimiter(new MemoryGuestBudgetStore(), "pep"), false);

    private static MockHttpServletRequest req(String ip) {
        MockHttpServletRequest r = new MockHttpServletRequest("GET", "/sitemap-index.xml");
        r.setRemoteAddr(ip);
        return r;
    }

    @Test
    void theSitemapIndexIsLimitedPerIpAndKeepsItsCacheHeader() {
        when(q.indexablePostCount()).thenReturn(0L);
        when(q.indexableProfileCount()).thenReturn(0L);
        ResponseEntity<?> first = c.index(req("203.0.113.5"));
        assertThat(first.getStatusCode().value()).isEqualTo(200);
        assertThat(first.getHeaders().getFirst("Cache-Control")).contains("s-maxage=3600");
        ResponseEntity<?> last = first;
        for (int i = 0; i < 60; i++) last = c.index(req("203.0.113.5"));
        assertThat(last.getStatusCode().value()).isEqualTo(429);
        assertThat(last.getHeaders().getFirst("Retry-After")).isNotNull();
        assertThat(c.index(req("203.0.113.6")).getStatusCode().value()).as("another address has its own budget").isEqualTo(200);
    }

    @Test
    void theShardsAreLimitedBeforeAnyQuery() {
        ResponseEntity<?> r = null;
        for (int i = 0; i < 60; i++) r = c.posts("1", req("203.0.113.9"));
        r = c.posts("1", req("203.0.113.9"));
        assertThat(r.getStatusCode().value()).isEqualTo(429);
        org.mockito.Mockito.verify(q, org.mockito.Mockito.atMost(40)).sitemapPosts(org.mockito.ArgumentMatchers.anyInt(), org.mockito.ArgumentMatchers.anyLong());
    }
}
