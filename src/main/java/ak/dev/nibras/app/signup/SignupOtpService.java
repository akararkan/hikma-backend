package ak.dev.nibras.app.signup;

import ak.dev.nibras.app.security.crypto.Hashing;
import ak.dev.nibras.app.security.otp.OtpProperties;
import ak.dev.nibras.app.signup.rules.SignupRules;
import ak.dev.nibras.app.signup.rules.SignupRules.OtpContext;
import ak.dev.nibras.app.signup.rules.SignupRules.OtpDecision;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.security.SecureRandom;
import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneOffset;

/**
 * One-time codes for phone sign-up (BRIEF Appendix A "OTP sending limits", AC8).
 *
 * <p>Separate from the legacy {@code OtpService}: its purposes, Postgres audit row and rate limiter (which lets everything through when Redis is down)
 * do not fit. Here every limit lives in Redis and the service <b>fails closed</b>: no Redis, no code.</p>
 *
 * <p>The decision itself is {@link SignupRules#decideOtpSend}; this class only keeps the counters it needs. Counters are fixed windows keyed by an HMAC of
 * the number / IP / device, so Redis never holds a number or an address in the clear. Nothing here logs a number, a code or an IP.</p>
 */
@Slf4j
@Service
public class SignupOtpService {

    /** Why a send or a check was refused. {@code retryAfterMs} may be null. */
    public static final class Refused extends RuntimeException {
        private final String why;
        private final Long retryAfterMs;
        public Refused(String why, Long retryAfterMs) { super(why, null, false, false); this.why = why; this.retryAfterMs = retryAfterMs; }
        public String why() { return why; }
        public Long retryAfterMs() { return retryAfterMs; }
    }

    /** What the caller needs after a successful send. {@code devCode} is non-null only in the development echo mode. */
    public record Sent(long resendAfterMs, String devCode) {}

    /** The result of checking a code. */
    public enum Check { OK, WRONG, EXPIRED, LOCKED }

    private final StringRedisTemplate redis;
    private final OtpProperties otpProps;
    private final SignupProperties props;
    private final SignupCodeSender sender;
    private final MeterRegistry metrics;
    private final String numberPepper;
    private final SecureRandom random = new SecureRandom();

    public SignupOtpService(StringRedisTemplate redis, OtpProperties otpProps, SignupProperties props, SignupCodeSender sender,
                            MeterRegistry metrics, @org.springframework.beans.factory.annotation.Value("${app.security.contact.pepper:${app.otp.pepper:}}") String numberPepper) {
        this.redis = redis; this.otpProps = otpProps; this.props = props; this.sender = sender; this.metrics = metrics; this.numberPepper = numberPepper;
    }

    /** The server pepper, for hashing the install id the same way everywhere. */
    String pepper() { return numberPepper; }

    /** The HMAC used everywhere for "this number": same as {@code users.phone_hmac}. */
    public String numberHmac(String e164) { return Hashing.hmacSha256Hex(e164, numberPepper); }

    private String h(String kind, String value) { return Hashing.hmacSha256Hex(kind + ":" + value, numberPepper); }

    private static final Duration HOUR = Duration.ofHours(1), DAY = Duration.ofHours(24);

    private long count(String key) {
        String v = redis.opsForValue().get(key);
        return v == null ? 0 : Long.parseLong(v);
    }
    /** Atomic INCR; the first increment of a window sets its expiry. Returns the value AFTER the increment. */
    private long bump(String key, Duration ttl) {
        Long n = redis.opsForValue().increment(key);
        if (n == null) throw new IllegalStateException("counter store returned no value");
        if (n == 1L) redis.expire(key, ttl);
        return n;
    }
    /** Give back one reservation. A key that had already expired would go negative with no expiry: drop it instead. */
    private void giveBack(String key) {
        try {
            Long v = redis.opsForValue().decrement(key);
            if (v != null && v < 0) redis.delete(key);
        } catch (RuntimeException ignored) {
            // Best effort: a reservation that is not given back only makes the limit stricter (fail closed).
        }
    }

    /**
     * Ask for a code. Throws {@link Refused} when a limit says no. The caller answers the same way whether or not the number has an account.
     *
     * <p>Limits are reserved <b>before</b> they are compared (INCR first, then compare the value the store returned), so N parallel requests cannot
     * all read "one left". The resend timer is taken with SET NX PX. A refused request gives its reservations back. {@link SignupRules#decideOtpSend}
     * stays the single place that holds the public limits: it is called with the counts as they were before this request's own increment.</p>
     */
    public Sent request(String e164, String region, String ip, String deviceHash) {
        java.util.List<String> reserved = new java.util.ArrayList<>();
        String timerKey = null;
        try {
            String nh = numberHmac(e164);
            long nowMs = System.currentTimeMillis();
            String day = LocalDate.now(ZoneOffset.UTC).toString();
            String ipKey = ip == null || ip.isBlank() ? null : "su:ip:" + h("ip", ip);
            String devKey = deviceHash == null ? null : "su:dev:" + deviceHash;
            Long lockUntil = parseLong(redis.opsForValue().get("su:lock:" + nh));
            int failed = (int) count("su:fail:" + nh);
            boolean countryAllowed = props.getAllowedRegions().contains(region);

            // Phase 1: the checks that need no reservation (country, lock). Nothing is counted when one of them refuses.
            OtpDecision pre = SignupRules.decideOtpSend(new OtpContext(nowMs, 0, 0, 0, 0, null, 0, failed, lockUntil, countryAllowed, Long.MAX_VALUE));
            if (!pre.allow()) return refuse(pre, region);

            // Phase 2: reserve, then decide on the counts from before our own increment.
            String insKey = "su:ins:" + nh, nhKey = "su:nh:" + nh, ndKey = "su:nd:" + nh, cbKey = "su:cb:" + region + ":" + day;
            long ins = bump(insKey, HOUR); reserved.add(insKey);
            java.util.List<Long> delays = SignupRules.OTP.RESEND_DELAYS_MS;
            long delay = delays.get(Math.min(Math.max((int) ins, 1), delays.size()) - 1);
            timerKey = "su:rl:" + nh;
            Boolean gotTimer = redis.opsForValue().setIfAbsent(timerKey, Long.toString(nowMs), Duration.ofMillis(delay));
            if (gotTimer == null) throw new IllegalStateException("resend timer returned no value");
            Long lastForRules = null;
            int sendsForRules = (int) ins - 1;
            if (!gotTimer) {
                timerKey = null;     // somebody else's timer: never delete it
                Long left = redis.getExpire("su:rl:" + nh, java.util.concurrent.TimeUnit.MILLISECONDS);
                long wait = left == null || left <= 0 ? 1_000L : left;
                int prior = Math.max(1, (int) ins - 1);
                long priorDelay = delays.get(Math.min(prior, delays.size()) - 1);
                lastForRules = nowMs - priorDelay + wait;   // makes the rule report exactly `wait` as the time left
                sendsForRules = prior;
            }
            long nhN = bump(nhKey, HOUR); reserved.add(nhKey);
            long ndN = bump(ndKey, DAY); reserved.add(ndKey);
            long ipN = 1, devN = 1;
            if (ipKey != null) { ipN = bump(ipKey, HOUR); reserved.add(ipKey); }
            if (devKey != null) { devN = bump(devKey, DAY); reserved.add(devKey); }
            long cbN = bump(cbKey, Duration.ofHours(26)); reserved.add(cbKey);

            OtpContext ctx = new OtpContext(nowMs, (int) (nhN - 1), (int) (ndN - 1), (int) (ipN - 1), (int) (devN - 1),
                    lastForRules, sendsForRules, failed, lockUntil, countryAllowed,
                    Math.max(0, props.getCountryDailyBudget() - (cbN - 1)));
            OtpDecision d = SignupRules.decideOtpSend(ctx);
            if (!d.allow()) {
                for (String k : reserved) giveBack(k);
                reserved.clear();
                if (timerKey != null) { redis.delete(timerKey); timerKey = null; }
                return refuse(d, region);
            }

            String code = String.format("%06d", random.nextInt(1_000_000));
            Duration ttl = Duration.ofMillis(SignupRules.OTP.TTL_MS);
            redis.opsForValue().set("su:code:" + nh, Hashing.hmacSha256Hex(code, otpProps.getPepper()), ttl);
            redis.opsForValue().set("su:att:" + nh, "0", ttl);
            boolean delivered = sender.send(e164, code);
            metrics.counter("signup.otp.sent", "region", safeRegion(region), "delivered", Boolean.toString(delivered)).increment();
            return new Sent(delay, props.isDevEchoCode() ? code : null);
        } catch (Refused r) {
            throw r;
        } catch (RuntimeException ex) {
            // Redis (or anything else) unavailable: fail closed. Never log the number.
            log.warn("[SIGNUP] one-time-code store unavailable: {}", ex.getClass().getSimpleName());
            throw new Refused("unavailable", null);
        }
    }

    private Sent refuse(OtpDecision d, String region) {
        metrics.counter("signup.otp.refused", "why", d.why().wire(), "region", safeRegion(region)).increment();
        throw new Refused(d.why().wire(), d.retryAfterMs());
    }

    /** Username look-ups allowed per sign-up session per minute (BRIEF section 6). */
    static final int USERNAME_CHECKS_PER_MINUTE = 30;

    /**
     * Counts one username look-up for this sign-up session (fixed one-minute window, keyed by an HMAC of the session id so Redis never holds it in
     * the clear). Returns {@code null} when allowed, otherwise the milliseconds to wait. Fails closed: when the store is down the answer is "wait".
     */
    public Long usernameCheckRetryAfterMs(String sessionId) {
        try {
            String key = "su:uc:" + h("sid", sessionId == null ? "" : sessionId);
            long n = bump(key, Duration.ofMinutes(1));
            if (n <= USERNAME_CHECKS_PER_MINUTE) return null;
            Long left = redis.getExpire(key, java.util.concurrent.TimeUnit.MILLISECONDS);
            return left == null || left <= 0 ? 60_000L : left;
        } catch (RuntimeException ex) {
            log.warn("[SIGNUP] username-check limiter unavailable: {}", ex.getClass().getSimpleName());
            return 60_000L;
        }
    }

    /** Check a code. A right code is spent. Ten wrong codes in an hour lock the number for 30 minutes. */
    public Check check(String e164, String rawCode, String region) {
        try {
            String nh = numberHmac(e164);
            Long lockUntil = parseLong(redis.opsForValue().get("su:lock:" + nh));
            if (lockUntil != null && System.currentTimeMillis() < lockUntil) return Check.LOCKED;
            String stored = redis.opsForValue().get("su:code:" + nh);
            if (stored == null) return Check.EXPIRED;
            Long attempts = redis.opsForValue().increment("su:att:" + nh);
            if (attempts != null && attempts > SignupRules.OTP.MAX_ATTEMPTS_PER_CODE) { redis.delete("su:code:" + nh); return Check.EXPIRED; }
            String code = normalizeCode(rawCode);
            if (code != null && Hashing.constantTimeEquals(Hashing.hmacSha256Hex(code, otpProps.getPepper()), stored)) {
                // DEL answers true to exactly one caller, so a code cannot be spent twice by parallel requests.
                Boolean spent = redis.delete("su:code:" + nh);
                if (!Boolean.TRUE.equals(spent)) return Check.EXPIRED;
                redis.delete("su:att:" + nh); redis.delete("su:fail:" + nh); redis.delete("su:ins:" + nh); redis.delete("su:rl:" + nh);
                metrics.counter("signup.otp.verified", "region", safeRegion(region)).increment();
                return Check.OK;
            }
            long fails = bump("su:fail:" + nh, HOUR);
            if (fails >= SignupRules.OTP.LOCK_AFTER_FAILURES_PER_HOUR) {
                redis.opsForValue().set("su:lock:" + nh, Long.toString(System.currentTimeMillis() + SignupRules.OTP.LOCK_MS), Duration.ofMillis(SignupRules.OTP.LOCK_MS));
                return Check.LOCKED;
            }
            return Check.WRONG;
        } catch (RuntimeException ex) {
            log.warn("[SIGNUP] one-time-code store unavailable on check: {}", ex.getClass().getSimpleName());
            return Check.EXPIRED;     // fail closed
        }
    }

    /** Tries left on the live code, for the "n tries left" hint. */
    public int attemptsLeft(String e164) {
        try { return Math.max(0, SignupRules.OTP.MAX_ATTEMPTS_PER_CODE - (int) count("su:att:" + numberHmac(e164))); }
        catch (RuntimeException ex) { return 0; }
    }

    /** Digits only (Arabic-Indic and Persian digits accepted, spaces dropped); null unless exactly 6. */
    static String normalizeCode(String raw) {
        if (raw == null) return null;
        StringBuilder b = new StringBuilder();
        for (char c : raw.toCharArray()) {
            if (c >= '\u0660' && c <= '\u0669') b.append((char) ('0' + c - '\u0660'));
            else if (c >= '\u06F0' && c <= '\u06F9') b.append((char) ('0' + c - '\u06F0'));
            else if (c >= '0' && c <= '9') b.append(c);
            else if (Character.isWhitespace(c) || c == '-' || c == '\u00A0') continue;
            else return null;
        }
        return b.length() == SignupRules.OTP.CODE_LENGTH ? b.toString() : null;
    }

    private static Long parseLong(String s) { return s == null ? null : Long.valueOf(s); }
    private static String safeRegion(String r) { return r == null ? "XX" : r.toUpperCase(java.util.Locale.ROOT); }
}
