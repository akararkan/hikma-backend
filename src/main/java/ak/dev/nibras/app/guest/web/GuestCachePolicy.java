package ak.dev.nibras.app.guest.web;

import ak.dev.nibras.app.guest.rules.GuestRules;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;

import java.nio.charset.StandardCharsets;
import java.util.UUID;

/**
 * Cache headers of every guest answer (docs/guest/BRIEF.md 5.6), from {@link GuestRules#cachePolicy}: a guest answer is cacheable with the
 * endpoint's lifetime and {@code Vary: Accept-Encoding}; a request that carries credentials gets {@code private, no-store} and
 * {@code Vary: Authorization, Cookie}. Every answer says {@code X-Robots-Tag: noindex}. Success answers carry {@code Surrogate-Key: post:<id> user:<id>}.
 */
public final class GuestCachePolicy {

    private GuestCachePolicy() { }

    public static final String ATTR_CREDENTIALS = "ak.guest.credentials";
    /** ONE answer for hidden, missing, malformed, flag off. Short-lived and shared so a flood of misses is cheap. */
    public static final String NOT_FOUND_CACHE = "public, max-age=0, s-maxage=30";
    public static final byte[] NOT_FOUND_BODY = "{\"status\":404,\"error\":\"not_found\"}".getBytes(StandardCharsets.UTF_8);

    public static boolean hasCredentials(HttpServletRequest req) {
        return req.getHeader(HttpHeaders.AUTHORIZATION) != null || req.getHeader(HttpHeaders.COOKIE) != null;
    }

    public static boolean credentialed(HttpServletRequest req) {
        return Boolean.TRUE.equals(req.getAttribute(ATTR_CREDENTIALS));
    }

    public static HttpHeaders headers(GuestRules.Endpoint endpoint, boolean credentials, String surrogateKeys) {
        GuestRules.CachePolicy p = GuestRules.cachePolicy(endpoint, credentials);
        HttpHeaders h = new HttpHeaders();
        h.set(HttpHeaders.CACHE_CONTROL, p.cacheControl());
        h.set(HttpHeaders.VARY, p.vary());
        h.set("X-Robots-Tag", "noindex");
        if (surrogateKeys != null && !surrogateKeys.isBlank()) h.set("Surrogate-Key", surrogateKeys);
        return h;
    }

    public static <T> ResponseEntity<T> ok(T body, GuestRules.Endpoint endpoint, HttpServletRequest req, String surrogateKeys) {
        return ResponseEntity.ok().headers(headers(endpoint, credentialed(req), surrogateKeys)).contentType(MediaType.APPLICATION_JSON).body(body);
    }

    /** {@code Surrogate-Key} for a post: {@code post:<id> user:<authorId>}. */
    public static String surrogate(UUID postId, UUID authorId) {
        StringBuilder sb = new StringBuilder();
        if (postId != null) sb.append("post:").append(postId);
        if (authorId != null) sb.append(sb.length() > 0 ? " " : "").append("user:").append(authorId);
        return sb.toString();
    }

    /** The one 404. No message, no id, no path, no request id in the body; the same headers whatever the reason. */
    public static HttpHeaders notFoundHeaders(boolean credentials) {
        HttpHeaders h = new HttpHeaders();
        h.set(HttpHeaders.CACHE_CONTROL, credentials ? "private, no-store" : NOT_FOUND_CACHE);
        h.set(HttpHeaders.VARY, credentials ? "Authorization, Cookie" : "Accept-Encoding");
        h.set("X-Robots-Tag", "noindex");
        // The security headers are written explicitly so the filter's 404 and the controller's 404 carry exactly the same set.
        h.set("X-Content-Type-Options", "nosniff");
        h.set("X-Frame-Options", "DENY");
        h.set("X-XSS-Protection", "0");
        h.setContentType(MediaType.APPLICATION_JSON);
        return h;
    }

    public static ResponseEntity<byte[]> notFound(boolean credentials) {
        return ResponseEntity.status(HttpStatus.NOT_FOUND).headers(notFoundHeaders(credentials)).body(NOT_FOUND_BODY);
    }
}
