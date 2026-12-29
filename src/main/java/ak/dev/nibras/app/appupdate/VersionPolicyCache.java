package ak.dev.nibras.app.appupdate;

import ak.dev.nibras.app.appupdate.AppVersions.VersionPolicy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Where the policy is read from, fastest first:
 * <ol>
 *   <li>a 30 second copy in this process (what the 426 filter uses on every request);</li>
 *   <li>Redis, key {@code app:version-policy:<platform>}, 60 seconds, holding the policy exactly as the public endpoint serves it
 *       ({@code -} means "no row"); every admin write deletes the key;</li>
 *   <li>the database.</li>
 * </ol>
 * Redis down is not an error: the database answers. A stored policy that {@link AppVersions#parsePolicy} refuses (somebody edited a row by hand)
 * is treated as "no policy": the apps keep their last good one and the gate lets everybody in.
 *
 * <p>Another instance keeps its in-memory copy for up to 30 seconds after a write; "stop everything" therefore works everywhere within about
 * 30 seconds (and within the CDN's {@code max-age} for the apps' own fetch).</p>
 */
@Slf4j
@Component
public class VersionPolicyCache {

    public static final String KEY_PREFIX = "app:version-policy:";
    public static final Duration REDIS_TTL = Duration.ofSeconds(60);
    public static final long MEMORY_TTL_MS = 30_000;
    private static final String NONE = "-";

    private record Mem(Optional<VersionPolicy> policy, long expiresAt) { }
    /** The body served by the endpoint and its validator. */
    public record Body(String json, String etag) { }

    private final VersionPolicyStore store;
    private final PolicyKv kv;
    private final Clock clock;
    private final ConcurrentHashMap<String, Mem> memory = new ConcurrentHashMap<>();

    @Autowired
    public VersionPolicyCache(VersionPolicyStore store, PolicyKv kv) {
        this(store, kv, Clock.systemUTC());
    }

    public VersionPolicyCache(VersionPolicyStore store, PolicyKv kv, Clock clock) {
        this.store = store;
        this.kv = kv;
        this.clock = clock;
    }

    static String key(String platform) {
        return KEY_PREFIX + platform;
    }

    /** The policy for the gate. May throw when the database is unreachable and Redis has nothing; the filter turns any exception into "allow". */
    public Optional<VersionPolicy> policy(String platform) {
        long now = clock.millis();
        Mem m = memory.get(platform);
        if (m != null && m.expiresAt > now) return m.policy;
        Optional<VersionPolicy> p = body(platform).map(b -> parse(b.json(), platform));
        memory.put(platform, new Mem(p, now + MEMORY_TTL_MS));
        return p;
    }

    /** The JSON body of the public endpoint (Redis, then the database), or empty when there is no usable row. */
    public Optional<Body> body(String platform) {
        String cached = null;
        try {
            cached = kv.get(key(platform));
        } catch (RuntimeException e) {
            log.debug("[APP-UPDATE] redis read failed, using the database");
        }
        if (cached != null) {
            if (NONE.equals(cached)) return Optional.empty();
            return Optional.of(new Body(cached, PolicyJson.etag(cached)));
        }
        Optional<String> json = store.find(platform).map(PolicyJson::toJson);
        if (json.isPresent() && parse(json.get(), platform) == null) {
            log.warn("[APP-UPDATE] the stored policy for {} is not valid and is ignored", platform);
            json = Optional.empty();
        }
        try {
            kv.set(key(platform), json.orElse(NONE), REDIS_TTL);
        } catch (RuntimeException e) {
            log.debug("[APP-UPDATE] redis write failed");
        }
        return json.map(j -> new Body(j, PolicyJson.etag(j)));
    }

    private static VersionPolicy parse(String json, String platform) {
        try {
            AppVersions.PolicyResult r = AppVersions.parsePolicy(PolicyJson.parseAny(json), platform);
            return r.value();
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            return null;
        }
    }

    /** After every admin write: forget the key and this process's copy. A Redis failure is logged, not thrown (the 60 seconds end it anyway). */
    public void evict(String platform) {
        memory.remove(platform);
        try {
            kv.delete(key(platform));
        } catch (RuntimeException e) {
            log.warn("[APP-UPDATE] could not evict the cache key for {}: the old policy lives at most {} seconds", platform, REDIS_TTL.toSeconds());
        }
    }
}
