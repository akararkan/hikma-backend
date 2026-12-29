package ak.dev.nibras.app.share;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

class OriginUtilTest {

    @AfterEach
    void reset() { OriginUtil.configure(null); }

    private static MockHttpServletRequest hostile() {
        MockHttpServletRequest r = new MockHttpServletRequest("GET", "/api/v1/posts/x/share-link");
        r.addHeader("X-Forwarded-Host", "attacker.example");
        r.addHeader("X-Forwarded-Proto", "http");
        r.addHeader("Host", "attacker.example");
        return r;
    }

    @Test
    void theConfiguredBaseUrlWinsAndForwardedHeadersAreIgnored() {
        OriginUtil.configure("https://nibras.example.org/");
        assertEquals("https://nibras.example.org", OriginUtil.origin(hostile()));
    }

    @Test
    void withoutConfigurationForwardedHostIsStillNeverRead() {
        MockHttpServletRequest r = new MockHttpServletRequest("GET", "/api/v1/posts/x/share-link");
        r.addHeader("X-Forwarded-Host", "attacker.example");
        r.addHeader("X-Forwarded-Proto", "https");
        r.setServerName("internal.local");
        r.setScheme("http");
        r.setServerPort(8080);
        String o = OriginUtil.origin(r);
        assertFalse(o.contains("attacker"), o);
        assertEquals("http://internal.local:8080", o);
    }
}
