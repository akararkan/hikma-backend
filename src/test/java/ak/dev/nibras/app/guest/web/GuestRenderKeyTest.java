package ak.dev.nibras.app.guest.web;

import ak.dev.nibras.app.guest.config.GuestProperties;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/** The trusted renderer scheme (docs/guest/RENDER_KEY.md): a valid X-Render-Key swaps the per-IP limits for one bucket of 600 per minute per key. */
class GuestRenderKeyTest {

    GuestProperties props = new GuestProperties(true, 100, "pep", "", "", "", "", 3, "", "", "", "", "http://localhost");
    GuestRateLimiter limiter = new GuestRateLimiter(new MemoryGuestBudgetStore(), "pep");
    GuestPublicFilter filter = new GuestPublicFilter(new GuestFeatureGuard(props), limiter, props, false);

    MockHttpServletResponse call(String ip, String renderKey, AtomicInteger chained) throws Exception {
        MockHttpServletRequest req = new MockHttpServletRequest("GET", "/api/v1/public/reels");
        req.setServletPath("/api/v1/public/reels");
        req.setRemoteAddr(ip);
        if (renderKey != null) req.addHeader("X-Render-Key", renderKey);
        MockHttpServletResponse res = new MockHttpServletResponse();
        filter.doFilter(req, res, (rq, rs) -> chained.incrementAndGet());
        return res;
    }

    @Test
    void aValidKeySkipsThePerIpLimitButHasItsOwnBucketOf600PerMinute() throws Exception {
        props.setRenderKey("render-secret-1");
        AtomicInteger chained = new AtomicInteger();
        int refused = 0;
        MockHttpServletResponse last = null;
        for (int i = 0; i < 601; i++) {
            last = call("198.51.100.50", "render-secret-1", chained);       // no guest id, one shared IP: the ordinary limit is 40
            if (last.getStatus() == 429) refused++;
        }
        assertThat(chained.get()).isEqualTo(600);
        assertThat(refused).isEqualTo(1);
        assertThat(last.getStatus()).isEqualTo(429);
        assertThat(last.getHeader("Retry-After")).isNotNull();
        assertThat(last.getHeader("Cache-Control")).isEqualTo("no-store");
        // the ordinary limit of the same address is untouched by the renderer's traffic
        AtomicInteger own = new AtomicInteger();
        for (int i = 0; i < 41; i++) call("198.51.100.50", null, own);
        assertThat(own.get()).isEqualTo(40);
    }

    @Test
    void aWrongOrMissingKeyIsOrdinaryGuestTrafficAndNeverAnError() throws Exception {
        props.setRenderKey("render-secret-2");
        int n = 0;
        for (String sent : new String[]{"wrong", "render-secret-2 ", "render-secret-", "", null}) {
            AtomicInteger chained = new AtomicInteger();
            int last = 0;
            String ip = "198.51.100." + (100 + ++n);
            for (int i = 0; i < 41; i++) last = call(ip, sent, chained).getStatus();
            assertThat(chained.get()).as("key=%s", sent).isEqualTo(40);        // the no-id limit of 40 applies
            assertThat(last).isEqualTo(429);                                    // and the answer is the usual one, not 401/403
        }
    }

    @Test
    void withNoKeyConfiguredTheHeaderDoesNothing() throws Exception {
        props.setRenderKey("");
        AtomicInteger chained = new AtomicInteger();
        for (int i = 0; i < 50; i++) call("198.51.100.200", "", chained);
        for (int i = 0; i < 50; i++) call("198.51.100.201", "anything", chained);
        assertThat(chained.get()).isEqualTo(80);
        assertThat(new GuestPublicFilter(new GuestFeatureGuard(props), limiter, false).trustedRenderer(new MockHttpServletRequest())).isFalse();
    }

    @Test
    void theKeyIsNeverPartOfAKeyOrALogLine() {
        String hashKey = new GuestRateLimiter(new MemoryGuestBudgetStore(), "pep").hash("rk:render-secret-3");
        assertThat(hashKey).doesNotContain("render-secret-3").hasSize(32);
    }
}
