package ak.dev.nibras.app.appupdate;

import java.time.Duration;

/** The few string commands the update code needs from Redis, behind an interface so the rules can be tested without one. Keys always start with {@link VersionPolicyCache#KEY_PREFIX}. */
public interface PolicyKv {
    String get(String key);

    void set(String key, String value, Duration ttl);

    void delete(String key);

    /** Adds one and returns the new count; the time to live is set when the counter is created. */
    long incr(String key, Duration ttlOnCreate);
}
