package ak.dev.nibras.app.config;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Single source of truth for the browser origins the API trusts — shared by
 * the REST CORS configuration and the WebSocket/STOMP handshake.
 *
 * <p>Exact origins only (scheme + host + port, no path, no trailing slash):
 * the CORS spec forbids {@code *} together with credentials. Add a production
 * domain here, or without a redeploy via the {@code CORS_ORIGINS} env var
 * (comma-separated, same format).</p>
 */
@Component
public class CorsOrigins {

    private static final List<String> BASELINE = List.of(
            // production
            "https://ika-frontend-six.vercel.app",
            // local Vite dev server (default + common alt port)
            "http://localhost:5173",
            "http://localhost:5174",
            "http://127.0.0.1:5173",
            "http://127.0.0.1:5174",
            // local Next.js / generic dev server
            "http://localhost:3000",
            "http://127.0.0.1:3000"
    );

    private final String extra;

    public CorsOrigins(@Value("${app.cors.allowed-origins:}") String extra) {
        this.extra = extra;
    }

    public List<String> allowedOrigins() {
        List<String> origins = new ArrayList<>(BASELINE);
        if (extra != null && !extra.isBlank()) {
            Arrays.stream(extra.split(","))
                    .map(String::trim)
                    .filter(s -> !s.isBlank())
                    .forEach(origins::add);
        }
        return origins;
    }
}
