package ak.dev.nibras.app.translation;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;

/** Shared JDK-HttpClient transport for the provider adapters: HTTP/1.1, bounded timeouts, status → stable codes. */
final class HttpTranslationSupport {

    private final HttpClient client;
    private final Duration timeout;

    HttpTranslationSupport(TranslationProperties props) {
        this.client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofMillis(Math.max(500, props.getConnectTimeoutMs()))).build();
        this.timeout = Duration.ofMillis(Math.max(1000, props.getTimeoutMs()));
    }

    String post(String url, String contentType, String body, Map<String, String> headers) {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(url)).timeout(timeout)
                .header("Content-Type", contentType).header("Accept", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body));
        if (headers != null) headers.forEach(b::header);
        HttpResponse<String> r;
        try {
            r = client.send(b.build(), HttpResponse.BodyHandlers.ofString());
        } catch (IOException e) {
            throw new TranslationException("TRANSLATION_FAILED", "provider unreachable: " + e.getClass().getSimpleName(), true);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new TranslationException("TRANSLATION_FAILED", "interrupted", true);
        }
        int s = r.statusCode();
        if (s >= 200 && s < 300) return r.body();
        if (s == 429) throw new TranslationException("TRANSLATION_RATE_LIMITED", "provider rate limit", true);
        if (s == 400 || s == 422) throw new TranslationException("TRANSLATION_LANGUAGE_UNSUPPORTED", "provider refused the request (HTTP " + s + ")", false);
        if (s == 401 || s == 403) throw new TranslationException("TRANSLATION_FAILED", "provider rejected the credentials (HTTP " + s + ")", false);
        throw new TranslationException("TRANSLATION_FAILED", "provider error (HTTP " + s + ")", s >= 500);
    }

    static String form(Map<String, String> fields) {
        StringBuilder sb = new StringBuilder();
        fields.forEach((k, v) -> {
            if (v == null) return;
            if (!sb.isEmpty()) sb.append('&');
            sb.append(java.net.URLEncoder.encode(k, java.nio.charset.StandardCharsets.UTF_8)).append('=')
              .append(java.net.URLEncoder.encode(v, java.nio.charset.StandardCharsets.UTF_8));
        });
        return sb.toString();
    }
}
