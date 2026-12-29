package ak.dev.nibras.app.signup;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

import static org.junit.jupiter.api.Assertions.assertEquals;

class SignupClientIpTest {

    private static MockHttpServletRequest req(String xff) {
        MockHttpServletRequest r = new MockHttpServletRequest();
        r.setRemoteAddr("192.0.2.10");
        if (xff != null) r.addHeader("X-Forwarded-For", xff);
        return r;
    }

    @Test
    void headerIsIgnoredByDefault() {
        assertEquals("192.0.2.10", SignupController.clientIp(req("1.2.3.4"), false));
        assertEquals(false, new SignupProperties().isTrustForwardedFor());
    }

    @Test
    void whenTrustedTheLastEntryIsUsedNotTheFirst() {
        assertEquals("198.51.100.9", SignupController.clientIp(req("1.2.3.4, 5.6.7.8 , 198.51.100.9"), true));
        assertEquals("198.51.100.9", SignupController.clientIp(req("198.51.100.9"), true));
    }

    @Test
    void trustedButNoHeaderFallsBackToTheSocket() {
        assertEquals("192.0.2.10", SignupController.clientIp(req(null), true));
        assertEquals("192.0.2.10", SignupController.clientIp(req("  "), true));
    }
}
