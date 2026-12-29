package ak.dev.nibras.app.appupdate;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.util.HexFormat;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Per-IP limit of the public policy endpoint (120 a minute by default; the apps call it a few times a day). Same style as the guest limiter:
 * the address is hashed with the server pepper and only the hash is a key, so a raw address is never stored or logged. A fixed one-minute
 * window in Redis ({@code app:version-policy:rl:<hash>:<minute>}); when Redis is unreachable a per-process counter takes over (reads are
 * still served, never a 500 and never unlimited).
 */
@Component
public class PolicyRateLimiter {

    public record Outcome(boolean allowed, long retryAfterSeconds) { }

    private static final long WINDOW_MS = 60_000;

    private final PolicyKv kv;
    private final Clock clock;
    private final int limit;
    private final byte[] pepper;
    private final ConcurrentHashMap<String, long[]> local = new ConcurrentHashMap<>();   // key -> {windowStart, count}

    @Autowired
    public PolicyRateLimiter(PolicyKv kv, @Value("${app.update.policy-limit-per-minute:120}") int limit,
                             @Value("${app.guest.pepper:}") String guestPepper, @Value("${app.otp.pepper:}") String otpPepper) {
        this(kv, Clock.systemUTC(), limit, !guestPepper.isBlank() ? guestPepper : otpPepper);
    }

    public PolicyRateLimiter(PolicyKv kv, Clock clock, int limit, String pepper) {
        this.kv = kv;
        this.clock = clock;
        this.limit = limit;
        if (pepper == null || pepper.isBlank()) {
            byte[] r = new byte[32];
            new SecureRandom().nextBytes(r);
            this.pepper = r;
        } else {
            this.pepper = pepper.getBytes(StandardCharsets.UTF_8);
        }
    }

    public Outcome check(String clientIp) {
        long now = clock.millis();
        long window = now / WINDOW_MS;
        String h = hash(clientIp);
        long retry = Math.max(1, (window + 1) * WINDOW_MS / 1000 - now / 1000);
        long count;
        try {
            count = kv.incr(VersionPolicyCache.KEY_PREFIX + "rl:" + h + ":" + window, Duration.ofSeconds(90));
        } catch (RuntimeException e) {
            count = localCount(h, window);
        }
        return new Outcome(count <= limit, retry);
    }

    private long localCount(String h, long window) {
        if (local.size() > 50_000) local.clear();             // a flood of addresses cannot grow this without bound
        long[] cell = local.compute(h, (k, v) -> {
            if (v == null || v[0] != window) return new long[]{window, 1};
            v[1]++;
            return v;
        });
        return cell[1];
    }

    String hash(String ip) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            md.update(pepper);
            md.update((byte) 0);
            md.update(String.valueOf(ip).getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(md.digest(), 0, 16);
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
