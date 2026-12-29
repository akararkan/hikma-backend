package ak.dev.nibras.app.signup;

import ak.dev.nibras.app.user.dto.response.AuthResponse;
import ak.dev.nibras.app.user.service.AuthService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Phone sign-up (docs/signup/API.md). Public: the person has no account until {@code POST /complete}.
 * Request bodies are never logged by this class; nothing here echoes a number, a code, a birth date or a password.
 */
@RestController
@RequestMapping("/api/v1/signup")
@RequiredArgsConstructor
@PreAuthorize("permitAll()")
public class SignupController {

    private final SignupService service;
    private final SignupProperties props;
    private final AuthService authService;

    public record PhoneRequest(@NotBlank @Size(max = 40) String phone, @NotBlank @Size(max = 8) String region, @NotBlank @Size(min = 16, max = 128) String device) {}
    public record VerifyRequest(@NotBlank @Size(max = 40) String phone, @NotBlank @Size(max = 8) String region, @NotBlank @Size(max = 32) String code,
                                @NotBlank @Size(min = 16, max = 128) String device) {}
    public record NameRequest(@NotBlank String sessionId, @NotBlank @Size(max = 200) String first, @Size(max = 200) String last) {}
    public record BirthdayRequest(@NotBlank String sessionId, @NotBlank @Size(max = 10) String birthDate) {}
    public record CheckRequest(@NotBlank String sessionId, @Size(max = 7) List<@Size(max = 60) String> candidates) {}
    public record UsernameRequest(@NotBlank String sessionId, @NotBlank @Size(max = 60) String username) {}
    public record CompleteRequest(@NotBlank String sessionId, @NotBlank @Size(max = 300) String password, @Size(max = 8) String locale) {}

    @PostMapping("/phone")
    public ResponseEntity<Map<String, Object>> phone(@Valid @RequestBody PhoneRequest req, HttpServletRequest http) {
        SignupService.Started s = service.start(req.phone(), req.region(), req.device(), clientIp(http, props.isTrustForwardedFor()));
        ResponseEntity.BodyBuilder b = ResponseEntity.status(HttpStatus.ACCEPTED);
        if (s.devCode() != null && props.isDevEchoCode()) b.header("X-Dev-Code", s.devCode());
        return b.body(Map.of("sent", true, "resendAfterMs", s.resendAfterMs()));
    }

    @PostMapping("/otp/verify")
    public Map<String, Object> verify(@Valid @RequestBody VerifyRequest req) {
        SignupService.Verified v = service.verify(req.phone(), req.region(), req.code(), req.device());
        Map<String, Object> out = new LinkedHashMap<>();
        if (v.accountExists()) { out.put("accountExists", true); return out; }
        out.put("sessionId", v.sessionId());
        out.put("resumeStep", v.resumeStep());
        out.put("expiresAt", v.expiresAt());
        return out;
    }

    @GetMapping("/session/{sessionId}")
    public Map<String, Object> session(@PathVariable String sessionId) {
        SignupService.SessionView v = service.view(sessionId);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("resumeStep", v.resumeStep());
        out.put("first", v.first());
        out.put("last", v.last());
        out.put("username", v.username());
        out.put("expiresAt", v.expiresAt());
        return out;
    }

    @DeleteMapping("/session/{sessionId}")
    public ResponseEntity<Void> discard(@PathVariable String sessionId) {
        service.discard(sessionId);
        return ResponseEntity.noContent().build();
    }

    @PutMapping("/name")
    public Map<String, Object> name(@Valid @RequestBody NameRequest req) {
        var n = service.saveName(req.sessionId(), req.first(), req.last());
        return Map.of("ok", true, "full", n.full());
    }

    @PutMapping("/birthday")
    public Map<String, Object> birthday(@Valid @RequestBody BirthdayRequest req) {
        SignupService.Birthday b = service.saveBirthday(req.sessionId(), req.birthDate());
        return b.blocked() ? Map.of("blocked", "underage") : Map.of("ok", true, "ageGroup", b.ageGroup());
    }

    @PostMapping("/check-username")
    public Map<String, Object> check(@Valid @RequestBody CheckRequest req) {
        SignupService.Availability a = service.check(req.sessionId(), req.candidates());
        return Map.of("unavailable", a.unavailable().stream().map(u -> Map.of("username", u.username(), "why", u.why())).toList(),
                "suggestions", a.suggestions());
    }

    @PutMapping("/username")
    public Map<String, Object> username(@Valid @RequestBody UsernameRequest req) {
        SignupService.Held h = service.holdUsername(req.sessionId(), req.username());
        return Map.of("ok", true, "username", h.username(), "expiresAt", h.expiresAt());
    }

    @PostMapping("/complete")
    public ResponseEntity<Map<String, Object>> complete(@Valid @RequestBody CompleteRequest req, HttpServletResponse response) {
        SignupService.Completed c = service.complete(req.sessionId(), req.password(), req.locale());
        AuthResponse auth = authService.startSessionForNewAccount(service.account(c.userId()), response);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("accessToken", auth.getAccessToken());
        out.put("refreshToken", auth.getRefreshToken());
        out.put("tokenType", auth.getTokenType());
        out.put("expiresIn", auth.getExpiresIn());
        out.put("user", auth.getUser());
        out.put("nextStep", "interests");
        return ResponseEntity.status(HttpStatus.CREATED).body(out);
    }

    /**
     * The address the per-IP limit counts. The socket address unless {@code app.signup.trust-forwarded-for} is on; then the LAST
     * {@code X-Forwarded-For} entry (the one our own proxy appended), never the first, which the client controls.
     */
    public static String clientIp(HttpServletRequest req, boolean trustForwardedFor) {
        if (trustForwardedFor) {
            String fwd = req.getHeader("X-Forwarded-For");
            if (fwd != null && !fwd.isBlank()) {
                String[] parts = fwd.split(",");
                String last = parts[parts.length - 1].trim();
                if (!last.isEmpty()) return last;
            }
        }
        return req.getRemoteAddr();
    }
}
