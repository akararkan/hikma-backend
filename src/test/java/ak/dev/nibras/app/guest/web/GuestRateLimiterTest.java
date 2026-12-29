package ak.dev.nibras.app.guest.web;

import ak.dev.nibras.app.guest.rules.GuestRules.BudgetKind;
import org.junit.jupiter.api.Test;


import static org.assertj.core.api.Assertions.assertThat;

class GuestRateLimiterTest {
    private static String gid() {
        byte[] b = new byte[16];
        new java.security.SecureRandom().nextBytes(b);
        return java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(b);
    }


    private static final long T0 = 1_800_000_000_000L;

    private static GuestRateLimiter limiter() { return new GuestRateLimiter(new MemoryGuestBudgetStore(), "test-pepper"); }

    private static String id() { return gid(); }

    @Test
    void sixtyFirstPageRequestOfOneGuestIsRefusedWithRetryAfter() {
        GuestRateLimiter l = limiter();
        String g = id();
        for (int i = 0; i < 60; i++) assertThat(l.check(BudgetKind.PAGE, "10.0.0.1", g, T0 + i).allowed()).as("request %d", i + 1).isTrue();
        GuestRateLimiter.Outcome o = l.check(BudgetKind.PAGE, "10.0.0.1", g, T0 + 61);
        assertThat(o.allowed()).isFalse();
        assertThat(o.retryAfterSeconds()).isBetween(1L, 60L);
    }

    @Test
    void ipLimitHoldsEvenWhenTheGuestIdIsRotated() {
        GuestRateLimiter l = limiter();
        int ok = 0;
        for (int i = 0; i < 200; i++) if (l.check(BudgetKind.PAGE, "10.0.0.2", id(), T0 + i).allowed()) ok++;
        assertThat(ok).isEqualTo(120);                                    // per-IP page limit
    }

    @Test
    void noOrInvalidIdGetsTheStricterIpLimit() {
        GuestRateLimiter l = limiter();
        int ok = 0;
        for (int i = 0; i < 100; i++) if (l.check(BudgetKind.PAGE, "10.0.0.3", i % 2 == 0 ? null : "not-a-guest-id", T0 + i).allowed()) ok++;
        assertThat(ok).isEqualTo(40);
        GuestRateLimiter s = limiter();
        ok = 0;
        for (int i = 0; i < 100; i++) if (s.check(BudgetKind.SEARCH, "10.0.0.3", null, T0 + i).allowed()) ok++;
        assertThat(ok).isEqualTo(12);
    }

    @Test
    void kindsHaveSeparateCounters() {
        GuestRateLimiter l = limiter();
        String g = id();
        for (int i = 0; i < 20; i++) assertThat(l.check(BudgetKind.SEARCH, "10.0.0.4", g, T0 + i).allowed()).isTrue();
        assertThat(l.check(BudgetKind.SEARCH, "10.0.0.4", g, T0 + 30).allowed()).isFalse();
        assertThat(l.check(BudgetKind.DETAIL, "10.0.0.4", g, T0 + 31).allowed()).isTrue();
    }

    @Test
    void refusedRequestsAreNotRecordedAndTheWindowSlides() {
        GuestRateLimiter l = limiter();
        String g = id();
        for (int i = 0; i < 20; i++) l.check(BudgetKind.SEARCH, "10.0.0.5", g, T0);
        for (int i = 0; i < 500; i++) assertThat(l.check(BudgetKind.SEARCH, "10.0.0.5", g, T0 + 1000 + i).allowed()).isFalse();   // hammering changes nothing
        assertThat(l.check(BudgetKind.SEARCH, "10.0.0.5", g, T0 + 60_001).allowed()).isTrue();                                     // 60 s after the first stamps
    }

    @Test
    void redisDownFallsBackToTheStricterInstanceLimitAndNeverThrows() {
        GuestBudgetStore broken = (kind, ip, dev, now) -> { throw new IllegalStateException("redis down"); };
        GuestRateLimiter l = new GuestRateLimiter(broken, "test-pepper");
        int ok = 0;
        String g = id();
        for (int i = 0; i < 100; i++) {
            GuestRateLimiter.Outcome o = l.check(BudgetKind.PAGE, "10.0.0.6", g, T0 + i);
            assertThat(o.degraded()).isTrue();
            if (o.allowed()) ok++;
        }
        assertThat(ok).isEqualTo(40);                                    // the no-id limit
    }

    @Test
    void keysNeverContainTheRawAddressOrId() {
        java.util.List<String> keys = new java.util.ArrayList<>();
        GuestBudgetStore spy = (kind, ip, dev, now) -> { keys.add(ip); keys.add(dev); return new GuestBudgetStore.Decision(true, 0); };
        String g = id();
        new GuestRateLimiter(spy, "test-pepper").check(BudgetKind.PAGE, "203.0.113.77", g, T0);
        assertThat(keys).hasSize(2).allSatisfy(k -> assertThat(k).startsWith("g:").doesNotContain("203.0.113.77").doesNotContain(g));
    }
}
