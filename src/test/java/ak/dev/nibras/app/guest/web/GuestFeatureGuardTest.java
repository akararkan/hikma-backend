package ak.dev.nibras.app.guest.web;

import ak.dev.nibras.app.guest.config.GuestProperties;
import org.junit.jupiter.api.Test;


import static org.assertj.core.api.Assertions.assertThat;

class GuestFeatureGuardTest {
    private static String gid() {
        byte[] b = new byte[16];
        new java.security.SecureRandom().nextBytes(b);
        return java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(b);
    }


    private static GuestProperties props(boolean on, int pct) {
        GuestProperties p = new GuestProperties(on, pct, "pep", "", "", "", "", 3, "", "", "", "", "http://localhost");
        return p;
    }

    @Test
    void offMeansOffForEveryone() {
        GuestFeatureGuard g = new GuestFeatureGuard(props(false, 100));
        assertThat(g.allowed(gid())).isFalse();
        assertThat(g.allowed(null)).isFalse();
    }

    @Test
    void fullRolloutLetsEveryoneIn() {
        GuestFeatureGuard g = new GuestFeatureGuard(props(true, 100));
        assertThat(g.allowed(null)).isTrue();
        assertThat(g.allowed("junk")).isTrue();
    }

    @Test
    void partialRolloutNeedsAValidIdAndIsStable() {
        GuestFeatureGuard g = new GuestFeatureGuard(props(true, 30));
        assertThat(g.allowed(null)).isFalse();
        assertThat(g.allowed("not-an-id")).isFalse();
        int in = 0;
        for (int i = 0; i < 2000; i++) {
            String id = gid();
            boolean a = g.allowed(id);
            assertThat(g.allowed(id)).isEqualTo(a);           // stable per id
            assertThat(a).isEqualTo(GuestFeatureGuard.bucket(id) < 30);
            if (a) in++;
        }
        assertThat(in).isBetween(450, 750);                    // about 30 percent
    }

    @Test
    void zeroPercentIsNobody() {
        GuestFeatureGuard g = new GuestFeatureGuard(props(true, 0));
        assertThat(g.allowed(gid())).isFalse();
    }
}
