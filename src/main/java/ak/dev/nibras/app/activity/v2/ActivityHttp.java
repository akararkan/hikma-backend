package ak.dev.nibras.app.activity.v2;

import ak.dev.nibras.app.common.dto.ApiErrorResponse;
import ak.dev.nibras.app.common.exception.RateLimitExceededException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;

/** Response headers and time format shared by every Your Activity v2 endpoint (privacy rule 3). */
public final class ActivityHttp {

    public static final String CACHE_CONTROL = "private, no-store";
    public static final String VARY = "Authorization";

    /** Millisecond ISO-8601 in UTC, always three fraction digits: {@code 2026-12-26T09:00:00.000Z}. */
    private static final DateTimeFormatter ISO_MS =
            DateTimeFormatter.ofPattern("uuuu-MM-dd'T'HH:mm:ss.SSS'Z'").withZone(ZoneOffset.UTC);

    private ActivityHttp() {}

    /** Neither a CDN nor a shared proxy may keep a copy, and a cache must key on the caller. */
    public static void applyNoStore(HttpServletResponse res) {
        res.setHeader("Cache-Control", CACHE_CONTROL);
        res.setHeader("Pragma", "no-cache");
        res.addHeader("Vary", VARY);
    }

    public static String iso(Instant t) {
        return t == null ? null : ISO_MS.format(t.truncatedTo(ChronoUnit.MILLIS));
    }

    /** {@code 429 RATE_LIMITED} in the app's error shape, plus the {@code Retry-After} the contract asks for. */
    public static ResponseEntity<ApiErrorResponse> rateLimited(RateLimitExceededException ex, HttpServletRequest request) {
        Object ra = ex.getDetails().get("retryAfterSeconds");
        long retryAfter = ra instanceof Number n ? Math.max(1L, n.longValue()) : 60L;
        ApiErrorResponse body = ApiErrorResponse.builder()
                .status(HttpStatus.TOO_MANY_REQUESTS.value())
                .error(HttpStatus.TOO_MANY_REQUESTS.getReasonPhrase())
                .message(ex.getMessage())
                .path(request.getRequestURI())
                .errorCode(ex.getErrorCode())
                .details(ex.getDetails())
                .traceId(ak.dev.nibras.app.common.web.RequestIdFilter.current())
                .build();
        return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
                .header("Retry-After", String.valueOf(retryAfter))
                .body(body);
    }
}
