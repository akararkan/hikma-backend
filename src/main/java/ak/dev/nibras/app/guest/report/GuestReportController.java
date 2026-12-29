package ak.dev.nibras.app.guest.report;

import ak.dev.nibras.app.guest.web.GuestRateLimiter;
import ak.dev.nibras.app.signup.SignupController;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Optional;

/**
 * {@code POST /api/v1/public/reports}: the public report form (decision D7), the ONLY write on the public prefix. No token, no cookie.
 * Answers {@code 202 {"received":true}} for everything accepted OR silently dropped (honeypot, hidden or missing target), so the form cannot be used
 * to find out what exists. 400 only for malformed JSON, oversize fields or an unknown enum; 429 with {@code Retry-After} from the guest limiter.
 * The per-IP and per-guest-id limits ({@code REPORT}) run in {@code GuestPublicFilter}; the per-target limit runs here, BEFORE the target is looked up.
 * The body is read here, not bound by Spring, so a malformed body never reaches a message that could echo it. Nothing is logged.
 */
@RestController
@RequestMapping("/api/v1/public")
public class GuestReportController {

    private static final byte[] RECEIVED = "{\"received\":true}".getBytes(StandardCharsets.UTF_8);

    private final GuestRateLimiter limiter;
    private final GuestReportTargets targets;
    private final PublicReportService reports;
    private final boolean trustForwardedFor;

    public GuestReportController(GuestRateLimiter limiter, GuestReportTargets targets, PublicReportService reports,
                                 @Value("${app.signup.trust-forwarded-for:false}") boolean trustForwardedFor) {
        this.limiter = limiter;
        this.targets = targets;
        this.reports = reports;
        this.trustForwardedFor = trustForwardedFor;
    }

    @PostMapping("/reports")
    public ResponseEntity<byte[]> report(HttpServletRequest req) throws IOException {
        PublicReportRequest r = PublicReportRequest.parse(readBody(req));
        if (!r.honeypot) {
            String ip = SignupController.clientIp(req, trustForwardedFor);
            String targetKey = r.kind.name() + ":" + r.targetId.toLowerCase(Locale.ROOT);
            GuestRateLimiter.Outcome o = limiter.checkTarget(ip, targetKey);
            if (!o.allowed()) {
                return fixed(HttpStatus.TOO_MANY_REQUESTS, "{\"status\":429,\"error\":\"rate_limited\"}".getBytes(StandardCharsets.UTF_8),
                        Long.toString(Math.max(1, o.retryAfterSeconds())));
            }
            Optional<GuestReportTargets.Target> t = targets.resolve(r.kind, r.targetId);
            t.ifPresent(target -> reports.store(target, r));
        }
        return fixed(HttpStatus.ACCEPTED, RECEIVED, null);
    }

    /** At most {@link PublicReportRequest#MAX_BODY_BYTES} bytes; one more is a 400. */
    private static byte[] readBody(HttpServletRequest req) throws IOException {
        if (req.getContentLengthLong() > PublicReportRequest.MAX_BODY_BYTES) throw new PublicReportRequest.Malformed();
        try (InputStream in = req.getInputStream()) {
            byte[] b = in.readNBytes(PublicReportRequest.MAX_BODY_BYTES + 1);
            if (b.length > PublicReportRequest.MAX_BODY_BYTES) throw new PublicReportRequest.Malformed();
            return b;
        }
    }

    private static ResponseEntity<byte[]> fixed(HttpStatus s, byte[] json, String retryAfter) {
        HttpHeaders h = new HttpHeaders();
        h.setContentType(MediaType.APPLICATION_JSON);
        h.set(HttpHeaders.CACHE_CONTROL, "no-store");
        h.set("X-Robots-Tag", "noindex");
        if (retryAfter != null) h.set(HttpHeaders.RETRY_AFTER, retryAfter);
        return ResponseEntity.status(s).headers(h).body(json);
    }
}
