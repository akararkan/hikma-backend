package ak.dev.nibras.app.guest.events;

import ak.dev.nibras.app.guest.config.GuestProperties;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Collection;

@Slf4j
@Configuration
public class CdnPurgeConfig {

    @Bean
    public CdnPurgeClient cdnPurgeClient(GuestProperties p) {
        if (p.cdnPurgeUrl().isBlank()) {
            return keys -> log.debug("[GUEST] CDN purge of {} key(s): no purge-url configured", keys.size());
        }
        return new HttpCdnPurgeClient(p.cdnPurgeUrl(), p.cdnPurgeToken());
    }

    /** POSTs {@code {"keys":["post:..","user:.."]}} to the configured URL with an optional bearer token. Never throws. */
    static final class HttpCdnPurgeClient implements CdnPurgeClient {
        private final String url, token;
        private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();

        HttpCdnPurgeClient(String url, String token) { this.url = url; this.token = token; }

        @Override
        public void purge(Collection<String> keys) {
            if (keys.isEmpty()) return;
            try {
                StringBuilder body = new StringBuilder("{\"keys\":[");
                boolean first = true;
                for (String k : keys) {
                    if (!k.matches("^(post|user):[0-9a-f-]{36}$")) continue;
                    body.append(first ? "" : ",").append('"').append(k).append('"');
                    first = false;
                }
                body.append("]}");
                HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(5))
                        .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body.toString()));
                if (token != null && !token.isBlank()) b.header("Authorization", "Bearer " + token);
                HttpResponse<Void> r = http.send(b.build(), HttpResponse.BodyHandlers.discarding());
                if (r.statusCode() >= 300) log.warn("[GUEST] CDN purge answered {}", r.statusCode());
            } catch (Exception e) {
                log.warn("[GUEST] CDN purge failed: {}", e.getClass().getSimpleName());
            }
        }
    }
}
