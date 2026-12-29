package ak.dev.nibras.app.signup;

import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** A tiny in-memory stand-in for the string commands the sign-up code uses (atomic like Redis: every command holds one lock). Test only. */
final class FakeRedis {

    final Map<String, String> data = new HashMap<>();
    final Map<String, Long> expiresAt = new HashMap<>();
    final StringRedisTemplate template = mock(StringRedisTemplate.class);
    @SuppressWarnings("unchecked")
    final ValueOperations<String, String> ops = mock(ValueOperations.class);
    boolean down;

    FakeRedis() {
        when(template.opsForValue()).thenReturn(ops);
        when(ops.get(anyString())).thenAnswer(i -> { synchronized (this) { gate(); return live(i.getArgument(0)); } });
        when(ops.increment(anyString())).thenAnswer(i -> incr(i.getArgument(0), 1));
        when(ops.increment(anyString(), anyLong())).thenAnswer(i -> incr(i.getArgument(0), i.getArgument(1)));
        when(ops.decrement(anyString())).thenAnswer(i -> incr(i.getArgument(0), -1));
        when(ops.setIfAbsent(anyString(), anyString(), any(Duration.class))).thenAnswer(i -> {
            synchronized (this) {
                gate();
                String k = i.getArgument(0);
                if (live(k) != null) return false;
                data.put(k, i.getArgument(1));
                expiresAt.put(k, System.currentTimeMillis() + ((Duration) i.getArgument(2)).toMillis());
                return true;
            }
        });
        org.mockito.Mockito.doAnswer(i -> {
            synchronized (this) {
                gate();
                data.put(i.getArgument(0), i.getArgument(1));
                expiresAt.put(i.getArgument(0), System.currentTimeMillis() + ((Duration) i.getArgument(2)).toMillis());
            }
            return null;
        }).when(ops).set(anyString(), anyString(), any(Duration.class));
        when(template.delete(anyString())).thenAnswer(i -> { synchronized (this) { gate(); boolean had = live(i.getArgument(0)) != null; data.remove((String) i.getArgument(0)); expiresAt.remove((String) i.getArgument(0)); return had; } });
        when(template.expire(anyString(), any(Duration.class))).thenAnswer(i -> {
            synchronized (this) { gate(); expiresAt.put(i.getArgument(0), System.currentTimeMillis() + ((Duration) i.getArgument(1)).toMillis()); return true; }
        });
        when(template.getExpire(anyString(), any(TimeUnit.class))).thenAnswer(i -> {
            synchronized (this) {
                Long at = expiresAt.get((String) i.getArgument(0));
                return at == null ? -1L : Math.max(0, at - System.currentTimeMillis());
            }
        });
    }

    private void gate() { if (down) throw new IllegalStateException("redis down"); }

    private String live(String k) {
        Long at = expiresAt.get(k);
        if (at != null && at <= System.currentTimeMillis()) { data.remove(k); expiresAt.remove(k); }
        return data.get(k);
    }

    private synchronized Long incr(String k, long by) {
        gate();
        String cur = live(k);
        long v = (cur == null ? 0 : Long.parseLong(cur)) + by;
        data.put(k, Long.toString(v));
        return v;
    }

    synchronized long value(String k) { String v = live(k); return v == null ? 0 : Long.parseLong(v); }
}
