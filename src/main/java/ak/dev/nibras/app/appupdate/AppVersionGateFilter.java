package ak.dev.nibras.app.appupdate;

import ak.dev.nibras.app.appupdate.AppVersions.Gate;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.lang.NonNull;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.concurrent.atomic.AtomicLong;

/**
 * The server gate (docs/update/BRIEF.md 5.6 and 7): an app that is too old, or a version on the blocked list, gets HTTP 426
 * {@code {"code":"upgrade_required","minVersion":"..."}} before any authentication work is done.
 *
 * <p><b>Switched off by default</b> ({@code app.update.gate-enabled}, env {@code APP_UPDATE_GATE_ENABLED}): with the flag off this filter does
 * nothing at all. <b>Fail open</b>: any exception while deciding (Redis, database, a bad policy) means "allow" and a count, never a 5xx and never a
 * lock-out.</p>
 *
 * <p>Position: {@code HIGHEST_PRECEDENCE + 10}, after the request-id and server-timing filters and before Spring Security's chain (order -100), so before the
 * CORS filter, the JWT filter and the guest filter. A 426 therefore carries no CORS headers; that is fine because only the native apps are gated (the
 * web sends no {@code X-App-Platform} and refreshes itself through {@code /version.json}).</p>
 *
 * <p>What is checked: {@code /api/v1/**} requests that carry {@code X-App-Platform: ios|android}. Never gated: the policy endpoint, the admin policy
 * routes (the way to "stop everything"), health checks, preflights, requests without the platform header, and platform {@code web}.
 * {@code /api/v1/public/**} is gated like the rest for native apps (only headers are read; a guest browser sends none). A version header that is not a clean
 * version ({@code 2.1.0+412}) counts as no header. Only counts are logged: never a version, an address or a user.</p>
 */
@Slf4j
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 10)
public class AppVersionGateFilter extends OncePerRequestFilter {

    public static final String PLATFORM_HEADER = "X-App-Platform";
    public static final String VERSION_HEADER = "X-App-Version";
    public static final String MIN_VERSION_HEADER = "X-Min-App-Version";
    private static final String API_PREFIX = "/api/v1/";
    private static final String ADMIN_POLICY_PREFIX = "/api/v1/admin/app/version-policy";
    private static final long LOG_EVERY_MS = 60_000;

    private final VersionPolicyCache cache;
    private final Clock clock;
    private final boolean enabled;
    private final AtomicLong refused = new AtomicLong(), errors = new AtomicLong(), lastLog;

    @Autowired
    public AppVersionGateFilter(VersionPolicyCache cache, @Value("${app.update.gate-enabled:false}") boolean enabled) {
        this(cache, Clock.systemUTC(), enabled);
    }

    public AppVersionGateFilter(VersionPolicyCache cache, Clock clock, boolean enabled) {
        this.cache = cache;
        this.clock = clock;
        this.enabled = enabled;
        this.lastLog = new AtomicLong(clock.millis());
    }

    /** Counters since the start (also what the minute log line prints). */
    public long refusedCount() {
        return refused.get();
    }

    public long errorCount() {
        return errors.get();
    }

    @Override
    protected boolean shouldNotFilter(@NonNull HttpServletRequest req) {
        if (!enabled || "OPTIONS".equals(req.getMethod())) return true;
        String ctx = req.getContextPath();
        String path = req.getRequestURI();
        if (ctx != null && !ctx.isEmpty() && path.startsWith(ctx)) path = path.substring(ctx.length());
        return !path.startsWith(API_PREFIX)
                || path.equals(VersionPolicyController.PATH) || path.startsWith(VersionPolicyController.PATH + "/")
                || path.equals(ADMIN_POLICY_PREFIX) || path.startsWith(ADMIN_POLICY_PREFIX + "/");
    }

    @Override
    protected void doFilterInternal(@NonNull HttpServletRequest req, @NonNull HttpServletResponse res, @NonNull FilterChain chain)
            throws ServletException, IOException {
        Gate gate = Gate.ALLOW;
        try {
            String platform = req.getHeader(PLATFORM_HEADER);
            if ("ios".equals(platform) || "android".equals(platform)) {
                gate = cache.policy(platform).map(p -> AppVersions.serverGate(req.getHeader(VERSION_HEADER), p, clock.millis())).orElse(Gate.ALLOW);
            }
        } catch (RuntimeException e) {
            gate = Gate.ALLOW;                                  // fail open: a bug here must never lock people out
            errors.incrementAndGet();
        }
        if (!gate.allow()) {
            refused.incrementAndGet();
            countLog();
            res.setStatus(426);
            res.setContentType("application/json");
            res.setHeader("Cache-Control", "no-store");
            res.setHeader(MIN_VERSION_HEADER, gate.minVersion());
            res.getOutputStream().write(("{\"code\":\"upgrade_required\",\"minVersion\":\"" + gate.minVersion() + "\"}").getBytes(StandardCharsets.UTF_8));
            return;
        }
        if (errors.get() > 0) countLog();
        chain.doFilter(req, res);
    }

    /** At most one line a minute, counts only. */
    private void countLog() {
        long now = clock.millis();
        long last = lastLog.get();
        if (now - last < LOG_EVERY_MS || !lastLog.compareAndSet(last, now)) return;
        log.info("[APP-UPDATE] gate since start: {} refused (426), {} errors (allowed)", refused.get(), errors.get());
    }
}
