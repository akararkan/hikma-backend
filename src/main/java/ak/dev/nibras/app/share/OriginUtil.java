package ak.dev.nibras.app.share;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.annotation.PostConstruct;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * The origin ({@code scheme://host[:port]}) that share links are minted on. It is the configured web origin
 * ({@code nibras.base-url}, env NIBRAS_BASE_URL) and nothing the caller sent: {@code X-Forwarded-Host} and
 * {@code X-Forwarded-Proto} are NOT read (a caller must not be able to make the server mint a link on a host of its choosing, which a cache or a
 * client could then trust). Without a configured value (hand-wired unit tests) it falls back to the scheme and server name of the request itself.
 */
@Component
public final class OriginUtil {

    private static volatile String configured = "";

    @Value("${nibras.base-url:}")
    private String baseUrl;

    @PostConstruct
    void init() { configure(baseUrl); }

    /** Package-visible for tests: set (or clear with null/blank) the configured origin. */
    public static void configure(String base) {
        String b = base == null ? "" : base.trim();
        while (b.endsWith("/")) b = b.substring(0, b.length() - 1);
        configured = b;
    }

    public static String origin(HttpServletRequest request) {
        if (!configured.isEmpty()) return configured;
        if (request == null) return null;
        String scheme = request.getScheme();
        String host = request.getServerName();
        int port = request.getServerPort();
        boolean defaultPort = ("http".equals(scheme) && port == 80)
                || ("https".equals(scheme) && port == 443)
                || host.contains(":");
        return scheme + "://" + host + (defaultPort ? "" : ":" + port);
    }
}
