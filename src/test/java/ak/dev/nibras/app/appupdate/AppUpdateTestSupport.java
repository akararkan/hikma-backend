package ak.dev.nibras.app.appupdate;

import ak.dev.nibras.app.appupdate.AppVersions.NextMin;
import ak.dev.nibras.app.appupdate.AppVersions.VersionPolicy;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

/** Test helpers: an in-memory Redis stand-in that records every key it sees, a movable clock and policy builders. */
final class AppUpdateTestSupport {

    private AppUpdateTestSupport() { }

    /** Test-only {@link PolicyKv}. {@code down} makes every call throw, like an unreachable Redis. */
    static final class MapKv implements PolicyKv {
        final Map<String, String> data = new HashMap<>();
        final Map<String, Long> ttlSeconds = new HashMap<>();
        final java.util.Set<String> keysTouched = new java.util.LinkedHashSet<>();
        boolean down;
        /** When set, keys expire after their time to live, like Redis. */
        java.time.Clock clock;
        final Map<String, Long> expiresAt = new HashMap<>();

        private void expire(String key) {
            Long at = expiresAt.get(key);
            if (clock != null && at != null && at <= clock.millis()) { data.remove(key); ttlSeconds.remove(key); expiresAt.remove(key); }
        }

        private void gate(String key) {
            keysTouched.add(key);
            if (down) throw new IllegalStateException("redis is down");
        }

        @Override public synchronized String get(String key) { gate(key); expire(key); return data.get(key); }

        @Override public synchronized void set(String key, String value, Duration ttl) { gate(key); data.put(key, value); ttlSeconds.put(key, ttl.toSeconds()); if (clock != null) expiresAt.put(key, clock.millis() + ttl.toMillis()); }

        @Override public synchronized void delete(String key) { gate(key); data.remove(key); ttlSeconds.remove(key); }

        @Override public synchronized long incr(String key, Duration ttlOnCreate) {
            gate(key);
            expire(key);
            long n = Long.parseLong(data.getOrDefault(key, "0")) + 1;
            data.put(key, Long.toString(n));
            if (n == 1) { ttlSeconds.put(key, ttlOnCreate.toSeconds()); if (clock != null) expiresAt.put(key, clock.millis() + ttlOnCreate.toMillis()); }
            return n;
        }
    }

    /** A clock the test moves by hand. */
    static final class MutableClock extends Clock {
        final AtomicLong ms;

        MutableClock(long ms) { this.ms = new AtomicLong(ms); }

        void advance(long millis) { ms.addAndGet(millis); }

        @Override public java.time.ZoneId getZone() { return ZoneOffset.UTC; }

        @Override public Clock withZone(java.time.ZoneId zone) { return this; }

        @Override public Instant instant() { return Instant.ofEpochMilli(ms.get()); }

        @Override public long millis() { return ms.get(); }
    }

    static final long NOW = 1_798_545_600_000L;     // 2026-12-29T12:00:00Z, the golden file's clock

    static VersionPolicy policy(String platform, String latest, String min) {
        return new VersionPolicy(platform, latest, null, min, List.of(), null, null, 100, false, Map.of());
    }

    static VersionPolicy with(VersionPolicy p, String recommended, List<String> blocked, NextMin next, boolean requireHeader) {
        return new VersionPolicy(p.platform(), p.latest(), recommended, p.minSupported(), blocked, next, p.minOs(), p.rolloutPercent(), requireHeader, p.notes());
    }
}
