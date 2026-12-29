package ak.dev.nibras.app.common.cache;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpServletResponseWrapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;

/**
 * ┌──────────────────────────────────────────────────────────────────────────┐
 * │                       Idempotency-Key Filter                             │
 * │                                                                          │
 * │  Clients can pass {@code Idempotency-Key: <opaque-token>} on POST/PUT/   │
 * │  PATCH/DELETE requests. The first matching request runs as normal; the  │
 * │  response (status + body) is cached in Redis for 24 h. Subsequent       │
 * │  requests with the same key replay the cached response without          │
 * │  re-executing the handler — safe retries for mobile clients on flaky   │
 * │  networks (a double-tap on the heart can no longer double-react).       │
 * │                                                                          │
 * │  Keyed by {@code idem:{actor-or-ip}:{key}} so a stolen key by a         │
 * │  different actor can't replay someone else's response.                  │
 * │                                                                          │
 * │  Only intercepts mutating verbs. Idempotent-by-spec verbs (GET, HEAD,   │
 * │  OPTIONS) are passed straight through.                                  │
 * │                                                                          │
 * │  A key stands for exactly one request (method, path, query, body):      │
 * │  the same key with a different request is refused with 422, and a       │
 * │  second copy arriving while the first still runs gets 409 instead of    │
 * │  running twice.                                                          │
 * └──────────────────────────────────────────────────────────────────────────┘
 */
@Slf4j
@Component
@RequiredArgsConstructor
// Runs AFTER Spring Security's filter chain (its filters use negative orderings)
// so the SecurityContext is populated by the time we read the principal. Without
// this, every authenticated request fell back to {@code req.getRemoteAddr()} as
// the actor identifier — two users behind the same NAT/proxy would share an
// idempotency bucket and one user's POST could replay another's cached response.
@Order(Ordered.LOWEST_PRECEDENCE - 100)
public class IdempotencyFilter extends OncePerRequestFilter {

    private static final String HEADER  = "Idempotency-Key";
    private static final Duration TTL   = Duration.ofHours(24);
    private static final int MAX_BODY   = 64 * 1024;   // 64 KiB cap on cached body
    /** Bodies up to this size are part of the fingerprint; larger ones (uploads) are identified by length. */
    private static final int MAX_FINGERPRINT_BODY = 1024 * 1024;
    /** How long a request may hold its key before a retry is allowed to run it again. */
    private static final Duration LOCK_TTL = Duration.ofSeconds(60);

    private final StringRedisTemplate redis;
    private final ObjectMapper objectMapper;

    @Override
    protected void doFilterInternal(HttpServletRequest req,
                                    HttpServletResponse res,
                                    FilterChain chain) throws ServletException, IOException {
        String key = req.getHeader(HEADER);
        String method = req.getMethod();
        if (key == null || key.isBlank() || !isMutating(method)) {
            chain.doFilter(req, res);
            return;
        }
        if (key.length() > 255) {
            error(res, HttpStatus.BAD_REQUEST, "INVALID_IDEMPOTENCY_KEY", "Idempotency-Key is at most 255 characters.");
            return;
        }

        // Salt the cache key with the requester identity so a key leaked by one
        // user can't replay onto another's session.
        String actor = req.getUserPrincipal() != null
                ? req.getUserPrincipal().getName()
                : req.getRemoteAddr();
        String redisKey = "idem:" + actor + ":" + key;
        String lockKey  = "idem-lock:" + actor + ":" + key;

        // What this request is: method, path, query and body. A key may only ever
        // stand for one request — reusing it for another one is a client bug that
        // must not be answered with somebody else's response.
        BufferedRequest buffered = BufferedRequest.wrap(req, MAX_FINGERPRINT_BODY);
        String fingerprint = buffered.fingerprint();

        // Cache hit → replay verbatim (or refuse a different request under the same key).
        try {
            String cached = redis.opsForValue().get(redisKey);
            if (cached != null) {
                if (!fingerprint.equals(fingerprintOf(cached))) {
                    error(res, HttpStatus.UNPROCESSABLE_ENTITY, "IDEMPOTENCY_KEY_REUSED",
                            "This Idempotency-Key was already used for a different request.");
                    return;
                }
                replay(res, cached);
                return;
            }
        } catch (Exception ex) {
            log.debug("[IDEM] redis read failed: {} — falling through", ex.getMessage());
        }

        // A second request with the same key while the first is still running (a
        // double tap on a slow network) must not run the handler twice.
        boolean locked = true;
        try {
            locked = Boolean.TRUE.equals(redis.opsForValue().setIfAbsent(lockKey, fingerprint, LOCK_TTL));
        } catch (Exception ex) {
            log.debug("[IDEM] redis lock failed: {} — running unguarded", ex.getMessage());
        }
        if (!locked) {
            res.setHeader("Retry-After", "1");
            error(res, HttpStatus.CONFLICT, "IDEMPOTENCY_IN_PROGRESS",
                    "A request with this Idempotency-Key is still being processed. Retry in a moment.");
            return;
        }

        try {
            // Cache miss — run the handler, capture the response, then store.
            CapturingResponse capture = new CapturingResponse(res);
            chain.doFilter(buffered.request(), capture);
            capture.flushBuffer();

            if (capture.getStatus() < 400 && capture.body.size() <= MAX_BODY) {
                try {
                    String envelope = objectMapper.writeValueAsString(Map.of(
                            "status",      capture.getStatus(),
                            "contentType", capture.getContentType() != null ? capture.getContentType() : "application/json",
                            "fingerprint", fingerprint,
                            "body",        capture.body.toString(StandardCharsets.UTF_8)));
                    redis.opsForValue().set(redisKey, envelope, TTL);
                } catch (Exception ex) {
                    log.debug("[IDEM] redis write failed: {}", ex.getMessage());
                }
            }
        } finally {
            try {
                redis.delete(lockKey);
            } catch (Exception ex) {
                log.debug("[IDEM] redis unlock failed: {}", ex.getMessage());
            }
        }
    }

    @SuppressWarnings("unchecked")
    private String fingerprintOf(String envelope) {
        try {
            Object f = objectMapper.readValue(envelope, Map.class).get("fingerprint");
            return f == null ? "" : f.toString();
        } catch (Exception ex) {
            return "";
        }
    }

    private void error(HttpServletResponse res, HttpStatus status, String code, String message) throws IOException {
        res.setStatus(status.value());
        res.setContentType("application/json");
        objectMapper.writeValue(res.getOutputStream(), ak.dev.nibras.app.common.dto.ApiErrorResponse.builder()
                .status(status.value()).error(status.getReasonPhrase()).message(message).errorCode(code)
                .traceId(ak.dev.nibras.app.common.web.RequestIdFilter.current()).build());
    }

    /**
     * The request with its body read once, so it can be both fingerprinted and
     * handed on. Bodies over the limit (file uploads) are not buffered; their
     * fingerprint uses the content type and length instead.
     */
    private record BufferedRequest(HttpServletRequest request, String fingerprint) {

        static BufferedRequest wrap(HttpServletRequest req, int limit) throws IOException {
            String head = req.getMethod() + " " + req.getRequestURI() + "?" + (req.getQueryString() == null ? "" : req.getQueryString());
            String type = req.getContentType() == null ? "" : req.getContentType().toLowerCase();
            long length = req.getContentLengthLong();
            // Uploads and form posts are left unread (form parameters are parsed
            // from the original stream); they are identified by type and length.
            if (type.startsWith("multipart/") || type.startsWith("application/x-www-form-urlencoded")
                    || length > limit) {
                return new BufferedRequest(req, sha256(head + "|" + type.replaceAll(";\\s*boundary=.*", "") + "|" + length));
            }
            byte[] body = req.getInputStream().readAllBytes();
            HttpServletRequest replayable = new jakarta.servlet.http.HttpServletRequestWrapper(req) {
                @Override
                public jakarta.servlet.ServletInputStream getInputStream() {
                    java.io.ByteArrayInputStream in = new java.io.ByteArrayInputStream(body);
                    return new jakarta.servlet.ServletInputStream() {
                        @Override public boolean isFinished() { return in.available() == 0; }
                        @Override public boolean isReady() { return true; }
                        @Override public void setReadListener(jakarta.servlet.ReadListener l) { }
                        @Override public int read() { return in.read(); }
                        @Override public int read(byte[] b, int off, int len) { return in.read(b, off, len); }
                    };
                }

                @Override
                public java.io.BufferedReader getReader() {
                    return new java.io.BufferedReader(new java.io.InputStreamReader(getInputStream(),
                            getCharacterEncoding() != null ? java.nio.charset.Charset.forName(getCharacterEncoding())
                                    : StandardCharsets.UTF_8));
                }
            };
            return new BufferedRequest(replayable, sha256(head + "|" + sha256Bytes(body)));
        }

        private static String sha256(String s) {
            return sha256Bytes(s.getBytes(StandardCharsets.UTF_8));
        }

        private static String sha256Bytes(byte[] bytes) {
            try {
                return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(bytes));
            } catch (java.security.NoSuchAlgorithmException e) {
                throw new IllegalStateException(e);
            }
        }
    }

    @SuppressWarnings("unchecked")
    private void replay(HttpServletResponse res, String envelope) throws IOException {
        Map<String, Object> m;
        try {
            m = objectMapper.readValue(envelope, Map.class);
        } catch (Exception ex) {
            return; // bad envelope, just let the next call happen
        }
        Integer status = (Integer) m.get("status");
        String contentType = (String) m.get("contentType");
        String body = (String) m.get("body");
        if (status != null) res.setStatus(status);
        if (contentType != null) res.setContentType(contentType);
        res.setHeader("Idempotent-Replay", "true");
        if (body != null && !body.isEmpty()) res.getWriter().write(body);
    }

    private static boolean isMutating(String method) {
        return "POST".equals(method) || "PUT".equals(method)
            || "PATCH".equals(method) || "DELETE".equals(method);
    }

    /** Wraps the response so we can capture the body bytes after the handler writes them. */
    private static final class CapturingResponse extends HttpServletResponseWrapper {
        final ByteArrayOutputStream body = new ByteArrayOutputStream(1024);
        private PrintWriter writer;
        private jakarta.servlet.ServletOutputStream stream;

        CapturingResponse(HttpServletResponse delegate) { super(delegate); }

        @Override public PrintWriter getWriter() throws IOException {
            if (writer == null) {
                writer = new PrintWriter(new java.io.OutputStreamWriter(getOutputStream(), getCharacterEncoding() != null ? getCharacterEncoding() : "UTF-8"), true);
            }
            return writer;
        }

        @Override public jakarta.servlet.ServletOutputStream getOutputStream() throws IOException {
            if (stream == null) {
                final jakarta.servlet.ServletOutputStream original = super.getOutputStream();
                stream = new jakarta.servlet.ServletOutputStream() {
                    @Override public boolean isReady() { return original.isReady(); }
                    @Override public void setWriteListener(jakarta.servlet.WriteListener l) { original.setWriteListener(l); }
                    @Override public void write(int b) throws IOException {
                        body.write(b);
                        original.write(b);
                    }
                    @Override public void write(byte[] b, int off, int len) throws IOException {
                        body.write(b, off, len);
                        original.write(b, off, len);
                    }
                    @Override public void flush() throws IOException { original.flush(); }
                };
            }
            return stream;
        }

        @Override public void flushBuffer() throws IOException {
            if (writer != null) writer.flush();
            if (stream != null) stream.flush();
            super.flushBuffer();
        }
    }
}
