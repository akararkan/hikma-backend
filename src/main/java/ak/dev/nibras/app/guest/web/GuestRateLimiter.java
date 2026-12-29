package ak.dev.nibras.app.guest.web;

import ak.dev.nibras.app.guest.config.GuestProperties;
import ak.dev.nibras.app.guest.rules.GuestRules;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.HexFormat;

/**
 * Abuse limits for guests (docs/guest/BRIEF.md 5.5). Redis sorted sets {@code g:ip:<kind>:<hash>} and {@code g:dev:<kind>:<hash>}; the hash is
 * an HMAC-SHA256 (with the server pepper) of the IP address or guest id, so a raw address or id is never a key and never in a log.
 * A request with a valid guest id counts against the guest-id limit AND the IP limit; with a missing or invalid id only the stricter
 * "no id" IP limit applies. A refused request is not recorded. 429 carries {@code Retry-After}.
 *
 * <p>If Redis is unreachable, reads are still served but against a stricter in-memory limit per instance (the no-id limit), never a 500
 * and never unlimited.</p>
 */
@Slf4j
@Component
public class GuestRateLimiter {

    public record Outcome(boolean allowed, long retryAfterSeconds, boolean degraded) { }

    private final GuestBudgetStore redisStore;
    private final GuestBudgetStore fallback = new MemoryGuestBudgetStore();
    private final byte[] pepper;

    @org.springframework.beans.factory.annotation.Autowired
    public GuestRateLimiter(StringRedisTemplate redis, GuestProperties props) {
        this(new RedisGuestBudgetStore(redis), props.pepper());
    }

    public GuestRateLimiter(GuestBudgetStore primary, String pepper) {
        this.redisStore = primary;
        if (pepper == null || pepper.isBlank()) {
            byte[] random = new byte[32];
            new SecureRandom().nextBytes(random);
            this.pepper = random;
            log.warn("[GUEST] no app.guest.pepper / app.otp.pepper configured: limits use a random per-process key (set GUEST_PEPPER for several instances)");
        } else {
            this.pepper = pepper.getBytes(StandardCharsets.UTF_8);
        }
    }

    /** @param guestId the X-Guest-Id header value (validated here), or null */
    public Outcome check(GuestRules.BudgetKind kind, String clientIp, String guestId) {
        return check(kind, clientIp, guestId, System.currentTimeMillis());
    }

    public Outcome check(GuestRules.BudgetKind kind, String clientIp, String guestId, long nowMs) {
        String ipKey = "g:ip:" + kind.wire + ":" + hash("ip:" + clientIp);
        String devKey = GuestRules.isValidGuestId(guestId) ? "g:dev:" + kind.wire + ":" + hash("dev:" + guestId) : null;
        try {
            GuestBudgetStore.Decision d = redisStore.decide(kind, ipKey, devKey, nowMs);
            return new Outcome(d.allowed(), seconds(d.retryAfterMs()), false);
        } catch (Exception e) {
            // Redis down: serve, but with the stricter limit and a per-instance counter (documented)
            GuestBudgetStore.Decision d = fallback.decide(kind, ipKey, null, nowMs);
            return new Outcome(d.allowed(), seconds(d.retryAfterMs()), true);
        }
    }

    /** The public report form, same sender and same target: {@code REPORT_TARGET} budget (2 per hour). Keyed by the hash of IP and target; nothing raw is stored. */
    public Outcome checkTarget(String clientIp, String targetKey) {
        return checkTarget(clientIp, targetKey, System.currentTimeMillis());
    }

    public Outcome checkTarget(String clientIp, String targetKey, long nowMs) {
        return single(GuestRules.BudgetKind.REPORT_TARGET, "g:rt:" + hash("rt:" + clientIp + "|" + targetKey), nowMs);
    }

    /** The trusted renderer's own bucket ({@code RENDER}: 600 per minute per key). The key is hashed; the caller has already compared it in constant time. */
    public Outcome checkRender(String renderKey) {
        return checkRender(renderKey, System.currentTimeMillis());
    }

    public Outcome checkRender(String renderKey, long nowMs) {
        return single(GuestRules.BudgetKind.RENDER, "g:rk:" + hash("rk:" + renderKey), nowMs);
    }

    private Outcome single(GuestRules.BudgetKind kind, String key, long nowMs) {
        try {
            GuestBudgetStore.Decision d = redisStore.decide(kind, key, null, nowMs);
            return new Outcome(d.allowed(), seconds(d.retryAfterMs()), false);
        } catch (Exception e) {
            GuestBudgetStore.Decision d = fallback.decide(kind, key, null, nowMs);
            return new Outcome(d.allowed(), seconds(d.retryAfterMs()), true);
        }
    }

    private static long seconds(long ms) {
        return ms <= 0 ? 0 : Math.max(1, (ms + 999) / 1000);
    }

    String hash(String s) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(pepper, "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal(s.getBytes(StandardCharsets.UTF_8)), 0, 16);
        } catch (Exception e) {
            throw new IllegalStateException("hmac unavailable");
        }
    }
}
