package ak.dev.nibras.app.config;

import lombok.extern.slf4j.Slf4j;
import org.apache.hc.client5.http.ConnectionKeepAliveStrategy;
import org.apache.hc.client5.http.config.ConnectionConfig;
import org.apache.hc.client5.http.impl.async.HttpAsyncClientBuilder;
import org.apache.hc.client5.http.impl.nio.PoolingAsyncClientConnectionManagerBuilder;
import org.apache.hc.core5.http.HeaderElement;
import org.apache.hc.core5.http.message.MessageSupport;
import org.apache.hc.core5.util.TimeValue;
import co.elastic.clients.transport.rest5_client.low_level.Rest5ClientBuilder;
import org.springframework.boot.elasticsearch.autoconfigure.Rest5ClientBuilderCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.Iterator;

/**
 * Tunes the Elasticsearch low-level {@code Rest5Client} (Apache HttpClient 5,
 * the client Spring Boot 4 / Spring Data Elasticsearch 6 use) so pooled HTTP
 * connections never outlive the server side — the cause of the intermittent
 * {@code Connection is closed} warnings on the global search path and the
 * async indexer.
 *
 * <p>Each hook is a separate {@link Rest5ClientBuilderCustomizer} default
 * method, which Boot invokes from inside its own callback chain, so auth and
 * SSL set up by Boot stay intact.</p>
 *
 * <ul>
 *   <li>pool capped at {@value #MAX_CONN_TOTAL} total / {@value #MAX_CONN_PER_ROUTE} per route
 *       (HttpClient defaults are tiny and queue under burst);</li>
 *   <li>every pooled connection lives at most {@value #CONNECTION_TTL_MINUTES} minute(s);</li>
 *   <li>when the server sends no {@code Keep-Alive: timeout=…}, fall back to
 *       {@value #DEFAULT_KEEP_ALIVE_SECONDS}s instead of "forever".</li>
 * </ul>
 */
@Slf4j
@Configuration
public class ElasticsearchConfig {

    private static final long CONNECTION_TTL_MINUTES = 1;
    private static final long DEFAULT_KEEP_ALIVE_SECONDS = 15;
    private static final int MAX_CONN_TOTAL = 200;
    private static final int MAX_CONN_PER_ROUTE = 50;

    @Bean
    public Rest5ClientBuilderCustomizer elasticsearchPoolHygieneCustomizer() {
        return new Rest5ClientBuilderCustomizer() {

            @Override
            public void customize(Rest5ClientBuilder builder) {
                // no-op — pool tuning is applied through the finer-grained hooks below
            }

            @Override
            public void customize(HttpAsyncClientBuilder http) {
                http.setKeepAliveStrategy(keepAliveStrategy());
            }

            @Override
            public void customize(PoolingAsyncClientConnectionManagerBuilder pool) {
                pool.setMaxConnTotal(MAX_CONN_TOTAL)
                    .setMaxConnPerRoute(MAX_CONN_PER_ROUTE);
                log.info("[ES] pool tuning applied — maxConnTotal={}, maxConnPerRoute={}, connectionTTL={}min, fallbackKeepAlive={}s",
                        MAX_CONN_TOTAL, MAX_CONN_PER_ROUTE, CONNECTION_TTL_MINUTES, DEFAULT_KEEP_ALIVE_SECONDS);
            }

            @Override
            public void customize(ConnectionConfig.Builder connection) {
                connection.setTimeToLive(TimeValue.ofMinutes(CONNECTION_TTL_MINUTES));
            }
        };
    }

    /** Honours an explicit {@code Keep-Alive: timeout=…}, else a finite default. */
    private static ConnectionKeepAliveStrategy keepAliveStrategy() {
        return (response, context) -> {
            Iterator<HeaderElement> it = MessageSupport.iterate(response, "Keep-Alive");
            while (it.hasNext()) {
                HeaderElement el = it.next();
                String value = el.getValue();
                if (value != null && "timeout".equalsIgnoreCase(el.getName())) {
                    try {
                        return TimeValue.ofSeconds(Long.parseLong(value));
                    } catch (NumberFormatException ignored) {
                        // fall through to the default
                    }
                }
            }
            return TimeValue.ofSeconds(DEFAULT_KEEP_ALIVE_SECONDS);
        };
    }
}
