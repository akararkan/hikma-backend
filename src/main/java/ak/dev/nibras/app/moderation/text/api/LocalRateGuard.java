package ak.dev.nibras.app.moderation.text.api;

import ak.dev.nibras.app.common.exception.RateLimitExceededException;

import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * The same fixed-window budget as the shared {@code RateLimiter}, kept in this process. The shared limiter lets everything through when Redis is down
 * (availability first); the text check runs the model, so it gets a second, local count that never depends on Redis. Per node, so with several nodes
 * the real ceiling is the budget times the number of nodes; that is still a ceiling. Keys are cleaned as the windows pass.
 */
public final class LocalRateGuard {

    private final ConcurrentHashMap<String, AtomicInteger> counts = new ConcurrentHashMap<>();
    private volatile long lastClean = 0;

    public void check(String action, UUID actor, int burst, Duration window) {
        check(action, actor, burst, window, System.currentTimeMillis() / 1000L);
    }

    void check(String action, UUID actor, int burst, Duration window, long nowSeconds) {
        if (actor == null) return;
        long w = Math.max(1, window.getSeconds());
        long bucket = nowSeconds - (nowSeconds % w);
        clean(nowSeconds);
        int n = counts.computeIfAbsent(action + ":" + actor + ":" + bucket + ":" + w, k -> new AtomicInteger()).incrementAndGet();
        if (n > burst) throw new RateLimitExceededException(action, Math.max(1L, w - (nowSeconds - bucket)));
    }

    private void clean(long nowSeconds) {
        if (nowSeconds - lastClean < 60) return;
        lastClean = nowSeconds;
        counts.keySet().removeIf(k -> {
            String[] p = k.split(":");
            try {
                long bucket = Long.parseLong(p[p.length - 2]), w = Long.parseLong(p[p.length - 1]);
                return bucket + w < nowSeconds;
            } catch (RuntimeException e) {
                return true;
            }
        });
    }
}
