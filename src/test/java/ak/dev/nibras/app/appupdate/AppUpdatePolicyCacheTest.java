package ak.dev.nibras.app.appupdate;

import ak.dev.nibras.app.appupdate.AppUpdateTestSupport.MapKv;
import ak.dev.nibras.app.appupdate.AppUpdateTestSupport.MutableClock;
import ak.dev.nibras.app.appupdate.AppVersions.VersionPolicy;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static ak.dev.nibras.app.appupdate.AppUpdateTestSupport.NOW;
import static ak.dev.nibras.app.appupdate.AppUpdateTestSupport.policy;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** The cache layers: 30 s in this process, 60 s in Redis under app:version-policy:, evicted on every admin write; Redis down is not an error. */
class AppUpdatePolicyCacheTest {

    private VersionPolicyStore store;
    private MapKv kv;
    private MutableClock clock;
    private VersionPolicyCache cache;

    @BeforeEach
    void setUp() {
        store = mock(VersionPolicyStore.class);
        kv = new MapKv();
        clock = new MutableClock(NOW);
        cache = new VersionPolicyCache(store, kv, clock);
    }

    @Test
    void redisHoldsTheServedBodyFor60SecondsUnderTheUpdatePrefix() {
        when(store.find("android")).thenReturn(Optional.of(policy("android", "2.0.0", "1.0.0")));
        VersionPolicyCache.Body b = cache.body("android").orElseThrow();
        assertThat(kv.data).containsOnlyKeys("app:version-policy:android");
        assertThat(kv.data.get("app:version-policy:android")).isEqualTo(b.json());
        assertThat(kv.ttlSeconds.get("app:version-policy:android")).isEqualTo(60L);
        assertThat(b.etag()).matches("\"[0-9a-f]{32}\"");
        cache.body("android");
        verify(store, times(1)).find("android");                       // the second read came from Redis
        assertThat(kv.keysTouched).allMatch(k -> k.startsWith("app:version-policy:"));
    }

    @Test
    void theBodyHasExactlyTheFieldsOfSection61InOrderWithNullsKept() {
        when(store.find("ios")).thenReturn(Optional.of(policy("ios", "2.1.0", "1.8.0")));
        assertThat(cache.body("ios").orElseThrow().json()).isEqualTo(
                "{\"platform\":\"ios\",\"latest\":\"2.1.0\",\"recommended\":null,\"minSupported\":\"1.8.0\",\"blocked\":[],\"nextMin\":null,\"minOs\":null,"
                        + "\"rolloutPercent\":100,\"requireVersionHeader\":false,\"notes\":{}}");
    }

    @Test
    void noRowIsRememberedToo() {
        when(store.find("ios")).thenReturn(Optional.empty());
        assertThat(cache.body("ios")).isEmpty();
        assertThat(cache.body("ios")).isEmpty();
        verify(store, times(1)).find("ios");
        assertThat(kv.data.get("app:version-policy:ios")).isEqualTo("-");
    }

    @Test
    void anAdminWriteEvictsRedisAndTheProcessCopy() {
        when(store.find("android")).thenReturn(Optional.of(policy("android", "2.0.0", "1.0.0")));
        assertThat(cache.policy("android").orElseThrow().minSupported()).isEqualTo("1.0.0");
        when(store.find("android")).thenReturn(Optional.of(policy("android", "2.0.0", "1.9.0")));
        assertThat(cache.policy("android").orElseThrow().minSupported()).as("still the 30 second copy").isEqualTo("1.0.0");
        cache.evict("android");
        assertThat(kv.data).doesNotContainKey("app:version-policy:android");
        assertThat(cache.policy("android").orElseThrow().minSupported()).as("fresh after the eviction").isEqualTo("1.9.0");
        assertThat(cache.body("android").orElseThrow().json()).contains("\"minSupported\":\"1.9.0\"");
    }

    @Test
    void redisExpiryIsHonouredByRedisAndTheProcessCopyBy30Seconds() {
        when(store.find("android")).thenReturn(Optional.of(policy("android", "2.0.0", "1.0.0")));
        cache.policy("android");
        clock.advance(30_001);
        kv.data.clear();                                               // what the 60 second expiry does
        cache.policy("android");
        verify(store, times(2)).find("android");
    }

    @Test
    void redisDownFallsBackToTheDatabaseAndEvictionNeverThrows() {
        when(store.find("android")).thenReturn(Optional.of(policy("android", "2.0.0", "1.0.0")));
        kv.down = true;
        assertThat(cache.body("android")).isPresent();
        assertThat(cache.policy("android")).isPresent();
        cache.evict("android");                                        // logged, not thrown
    }

    @Test
    void aStoredPolicyThatParsePolicyRefusesIsIgnored() {
        VersionPolicy bad = new VersionPolicy("android", "1.0.0", null, "2.0.0", List.of(), null, null, 100, false, Map.of());     // min above latest
        when(store.find("android")).thenReturn(Optional.of(bad));
        assertThat(cache.body("android")).isEmpty();
        assertThat(cache.policy("android")).isEmpty();
    }

    @Test
    void aCorruptRedisValueIsIgnoredByThePolicyReader() {
        kv.data.put("app:version-policy:android", "{not json");
        assertThat(cache.policy("android")).isEmpty();
    }

    @Test
    void theRealRedisAdapterRefusesAnyKeyOutsideItsPrefix() {
        RedisPolicyKv real = new RedisPolicyKv(mock(org.springframework.data.redis.core.StringRedisTemplate.class));
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> real.get("g:ip:page:x")).isInstanceOf(IllegalArgumentException.class);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> real.set("users:1", "x", java.time.Duration.ofSeconds(1))).isInstanceOf(IllegalArgumentException.class);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> real.delete("*")).isInstanceOf(IllegalArgumentException.class);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> real.incr("rate:x", java.time.Duration.ofSeconds(1))).isInstanceOf(IllegalArgumentException.class);
    }
}
