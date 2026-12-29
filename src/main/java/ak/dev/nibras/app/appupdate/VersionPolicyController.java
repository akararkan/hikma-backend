package ak.dev.nibras.app.appupdate;

import ak.dev.nibras.app.signup.SignupController;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.nio.charset.StandardCharsets;
import java.util.Optional;

/**
 * {@code GET /api/v1/app/version-policy?platform=ios|android} (docs/update/BRIEF.md 6.1): public, no token, no cookie, never gated by the 426 filter.
 * 200 with the policy, 304 for a matching {@code If-None-Match}, 404 when the platform has no row (the apps keep their last good policy), 400 for any
 * other platform, 429 over the per-IP limit. The JWT filter skips this path (a stale token must not turn a public read into a 401).
 */
@RestController
@RequestMapping("/api/v1/app")
public class VersionPolicyController {

    public static final String PATH = "/api/v1/app/version-policy";
    static final String CACHE_OK = "public, max-age=60, stale-while-revalidate=300";

    private final VersionPolicyCache cache;
    private final PolicyRateLimiter limiter;
    private final boolean trustForwardedFor;

    public VersionPolicyController(VersionPolicyCache cache, PolicyRateLimiter limiter,
                                   @Value("${app.signup.trust-forwarded-for:false}") boolean trustForwardedFor) {
        this.cache = cache;
        this.limiter = limiter;
        this.trustForwardedFor = trustForwardedFor;
    }

    @GetMapping("/version-policy")
    @PreAuthorize("permitAll()")
    public ResponseEntity<byte[]> policy(@RequestParam(value = "platform", required = false) String platform, HttpServletRequest req,
                                         @RequestHeader(value = HttpHeaders.IF_NONE_MATCH, required = false) String ifNoneMatch) {
        PolicyRateLimiter.Outcome o = limiter.check(SignupController.clientIp(req, trustForwardedFor));
        if (!o.allowed()) {
            return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS).header(HttpHeaders.RETRY_AFTER, Long.toString(o.retryAfterSeconds()))
                    .cacheControl(CacheControl.noStore()).contentType(MediaType.APPLICATION_JSON)
                    .body("{\"status\":429,\"error\":\"rate_limited\"}".getBytes(StandardCharsets.UTF_8));
        }
        if (!VersionPolicyService.isPlatform(platform)) {
            return ResponseEntity.badRequest().cacheControl(CacheControl.noStore()).contentType(MediaType.APPLICATION_JSON)
                    .body("{\"code\":\"platform\"}".getBytes(StandardCharsets.UTF_8));
        }
        Optional<VersionPolicyCache.Body> body = cache.body(platform);
        if (body.isEmpty()) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).header(HttpHeaders.CACHE_CONTROL, "public, max-age=60").contentType(MediaType.APPLICATION_JSON)
                    .body("{\"code\":\"no_policy\"}".getBytes(StandardCharsets.UTF_8));
        }
        VersionPolicyCache.Body b = body.get();
        if (matches(ifNoneMatch, b.etag())) {
            return ResponseEntity.status(HttpStatus.NOT_MODIFIED).header(HttpHeaders.CACHE_CONTROL, CACHE_OK).eTag(b.etag()).build();
        }
        return ResponseEntity.ok().header(HttpHeaders.CACHE_CONTROL, CACHE_OK).eTag(b.etag()).contentType(MediaType.APPLICATION_JSON)
                .body(b.json().getBytes(StandardCharsets.UTF_8));
    }

    /** If-None-Match: a list of validators, {@code W/} prefixes allowed (a proxy may weaken them), or {@code *}. */
    static boolean matches(String header, String etag) {
        if (header == null || header.isBlank()) return false;
        if (header.trim().equals("*")) return true;
        for (String part : header.split(",")) {
            String t = part.trim();
            if (t.startsWith("W/")) t = t.substring(2);
            if (t.equals(etag)) return true;
        }
        return false;
    }
}
