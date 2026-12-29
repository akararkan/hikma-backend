package ak.dev.nibras.app.appupdate;

import ak.dev.nibras.app.appupdate.AppUpdateTestSupport.MapKv;
import ak.dev.nibras.app.appupdate.AppUpdateTestSupport.MutableClock;
import org.junit.jupiter.api.Test;

import static ak.dev.nibras.app.appupdate.AppUpdateTestSupport.NOW;
import static org.assertj.core.api.Assertions.assertThat;

/** The per-IP limit of the public policy endpoint: 120 a minute, hashed addresses only, still limited when Redis is down. */
class AppUpdateRateLimiterTest {

    @Test
    void the121stRequestInAMinuteIsRefusedAndTheNextMinuteStartsAgain() {
        MapKv kv = new MapKv();
        MutableClock clock = new MutableClock(NOW);                    // NOW is on a minute boundary
        PolicyRateLimiter l = new PolicyRateLimiter(kv, clock, 120, "pepper");
        for (int i = 0; i < 120; i++) assertThat(l.check("203.0.113.9").allowed()).as("request %d", i + 1).isTrue();
        PolicyRateLimiter.Outcome refused = l.check("203.0.113.9");
        assertThat(refused.allowed()).isFalse();
        assertThat(refused.retryAfterSeconds()).isBetween(1L, 60L);
        assertThat(l.check("198.51.100.7").allowed()).as("another address has its own counter").isTrue();
        clock.advance(60_000);
        assertThat(l.check("203.0.113.9").allowed()).isTrue();
    }

    @Test
    void onlyAHashOfTheAddressIsEverAKeyAndTheKeysCarryTheUpdatePrefixAndAnExpiry() {
        MapKv kv = new MapKv();
        PolicyRateLimiter l = new PolicyRateLimiter(kv, new MutableClock(NOW), 120, "pepper");
        l.check("203.0.113.9");
        l.check("2001:db8::1");
        assertThat(kv.keysTouched).hasSize(2).allMatch(k -> k.startsWith("app:version-policy:rl:"));
        assertThat(String.join(" ", kv.keysTouched)).doesNotContain("203.0.113.9").doesNotContain("2001:db8");
        assertThat(kv.ttlSeconds.values()).allMatch(t -> t > 60);
    }

    @Test
    void whenRedisIsDownAProcessCounterStillLimits() {
        MapKv kv = new MapKv();
        kv.down = true;
        PolicyRateLimiter l = new PolicyRateLimiter(kv, new MutableClock(NOW), 5, "pepper");
        for (int i = 0; i < 5; i++) assertThat(l.check("203.0.113.9").allowed()).isTrue();
        assertThat(l.check("203.0.113.9").allowed()).as("never unlimited").isFalse();
    }

    @Test
    void withoutAPepperARandomOneIsUsedAndTheHashIsStillStable() {
        PolicyRateLimiter l = new PolicyRateLimiter(new MapKv(), new MutableClock(NOW), 120, "");
        assertThat(l.hash("1.2.3.4")).isEqualTo(l.hash("1.2.3.4")).hasSize(32).isNotEqualTo(l.hash("1.2.3.5"));
    }
}
