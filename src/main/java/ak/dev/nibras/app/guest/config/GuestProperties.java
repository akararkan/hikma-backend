package ak.dev.nibras.app.guest.config;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Settings of guest mode (the public API for people who are not signed in).
 *
 * <ul>
 *   <li>{@code nibras.guest.enabled} (env GUEST_MODE_ENABLED, default true) and {@code nibras.guest.rollout-percent} (default 100): the
 *       kill switch and the staged roll-out. Production: set GUEST_MODE_ENABLED=false until the owner notice has been out 7 days.</li>
 *   <li>{@code app.guest.pepper} (GUEST_PEPPER, falls back to {@code app.otp.pepper}): HMAC key for IP and guest-id hashes in Redis keys.</li>
 *   <li>{@code app.guest.datasource.*}: the guest API's own connection pool (see {@link GuestDatabase}).</li>
 *   <li>{@code app.guest.cdn.purge-url}: where {@code CdnPurgeClient} sends purges (empty = none).</li>
 *   <li>{@code app.guest.media-base-url}: prefix for relative media paths in profile avatars (empty = keep the relative path).</li>
 * </ul>
 */
@Component
public class GuestProperties {

    private volatile boolean enabled;
    private volatile int rolloutPercent;
    private final String pepper;
    private final String otpPepper;
    private final String dbUrl;
    private final String dbUser;
    private final String dbPassword;
    private final int dbMaxPool;
    private final String cdnPurgeUrl;
    private final String cdnPurgeToken;
    private final String mediaBaseUrl;
    private final String purgeQueueSuffix;
    private final String baseUrl;

    /** {@code app.guest.render-key} (GUEST_RENDER_KEY): shared secret of the trusted web renderer; empty = the feature is off (docs/guest/RENDER_KEY.md). */
    @Value("${app.guest.render-key:}")
    private volatile String renderKey = "";

    public GuestProperties(
            @Value("${nibras.guest.enabled:true}") boolean enabled,
            @Value("${nibras.guest.rollout-percent:100}") int rolloutPercent,
            @Value("${app.guest.pepper:}") String pepper,
            @Value("${app.otp.pepper:}") String otpPepper,
            @Value("${app.guest.datasource.url:}") String dbUrl,
            @Value("${app.guest.datasource.username:}") String dbUser,
            @Value("${app.guest.datasource.password:}") String dbPassword,
            @Value("${app.guest.datasource.max-pool-size:8}") int dbMaxPool,
            @Value("${app.guest.cdn.purge-url:}") String cdnPurgeUrl,
            @Value("${app.guest.cdn.purge-token:}") String cdnPurgeToken,
            @Value("${app.guest.media-base-url:}") String mediaBaseUrl,
            @Value("${app.guest.purge.queue-suffix:}") String purgeQueueSuffix,
            @Value("${nibras.base-url:http://localhost:5173}") String baseUrl) {
        this.enabled = enabled;
        this.rolloutPercent = Math.max(0, Math.min(100, rolloutPercent));
        this.pepper = pepper;
        this.otpPepper = otpPepper;
        this.dbUrl = dbUrl;
        this.dbUser = dbUser;
        this.dbPassword = dbPassword;
        this.dbMaxPool = Math.max(2, dbMaxPool);
        this.cdnPurgeUrl = cdnPurgeUrl;
        this.cdnPurgeToken = cdnPurgeToken;
        this.mediaBaseUrl = mediaBaseUrl;
        this.purgeQueueSuffix = purgeQueueSuffix;
        this.baseUrl = baseUrl;
    }

    public String renderKey() { return renderKey == null ? "" : renderKey; }
    public void setRenderKey(String k) { this.renderKey = k == null ? "" : k; }
    public boolean isEnabled() { return enabled; }
    public int getRolloutPercent() { return rolloutPercent; }
    /** Tests and an admin hook may flip the switch at run time. */
    public void setEnabled(boolean enabled) { this.enabled = enabled; }
    public void setRolloutPercent(int p) { this.rolloutPercent = Math.max(0, Math.min(100, p)); }

    /** The pepper for hashes; blank when none is configured (the caller then uses a random per-process key and warns). */
    public String pepper() { return !pepper.isBlank() ? pepper : otpPepper; }
    public String dbUrl() { return dbUrl; }
    public String dbUser() { return dbUser; }
    public String dbPassword() { return dbPassword; }
    public int dbMaxPool() { return dbMaxPool; }
    public String cdnPurgeUrl() { return cdnPurgeUrl; }
    public String cdnPurgeToken() { return cdnPurgeToken; }
    public String mediaBaseUrl() { return mediaBaseUrl; }
    public String purgeQueueSuffix() { return purgeQueueSuffix; }
    public String baseUrl() { return baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl; }
}
