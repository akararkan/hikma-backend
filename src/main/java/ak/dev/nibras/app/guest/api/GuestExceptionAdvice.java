package ak.dev.nibras.app.guest.api;

import ak.dev.nibras.app.guest.web.GuestCachePolicy;
import jakarta.servlet.http.HttpServletRequest;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

import java.nio.charset.StandardCharsets;

/** Errors of the public API. Bodies are constants: no path, no id, no message, no request id, nothing the caller sent. Logs name only the exception class. */
@Slf4j
@RestControllerAdvice(assignableTypes = {GuestPublicController.class, ak.dev.nibras.app.guest.report.GuestReportController.class})
@Order(Ordered.HIGHEST_PRECEDENCE)
public class GuestExceptionAdvice {

    @ExceptionHandler(GuestNotFoundException.class)
    public ResponseEntity<byte[]> notFound(HttpServletRequest req) {
        return GuestCachePolicy.notFound(GuestCachePolicy.credentialed(req));
    }

    @ExceptionHandler({GuestCursor.BadCursor.class, GuestPublicService.BadRequest.class, ak.dev.nibras.app.guest.report.PublicReportRequest.Malformed.class,
            org.springframework.web.method.annotation.MethodArgumentTypeMismatchException.class,
            org.springframework.web.bind.MissingServletRequestParameterException.class})
    public ResponseEntity<byte[]> badRequest() {
        return fixed(HttpStatus.BAD_REQUEST, "{\"status\":400,\"error\":\"bad_request\"}", null);
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<byte[]> unavailable(Exception e) {
        log.warn("[GUEST] a public request failed: {}", e.getClass().getSimpleName());
        return fixed(HttpStatus.SERVICE_UNAVAILABLE, "{\"status\":503,\"error\":\"unavailable\"}", "5");
    }

    private static ResponseEntity<byte[]> fixed(HttpStatus s, String json, String retryAfter) {
        HttpHeaders h = new HttpHeaders();
        h.setContentType(MediaType.APPLICATION_JSON);
        h.set(HttpHeaders.CACHE_CONTROL, "no-store");
        h.set("X-Robots-Tag", "noindex");
        if (retryAfter != null) h.set(HttpHeaders.RETRY_AFTER, retryAfter);
        return ResponseEntity.status(s).headers(h).body(json.getBytes(StandardCharsets.UTF_8));
    }
}
