package ak.dev.nibras.app.user.controller;

import ak.dev.nibras.app.user.dto.request.AuthRequests;
import ak.dev.nibras.app.user.dto.response.AuthResponse;
import ak.dev.nibras.app.user.service.AuthService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

/**
 * Authentication endpoints.
 *
 * <p>Tokens are delivered via <b>two channels simultaneously</b>:
 * <ul>
 *   <li><b>HttpOnly cookies</b> — for browser clients</li>
 *   <li><b>JSON response body</b> — for mobile/API clients</li>
 * </ul>
 *
 * <pre>
 *   POST /api/v1/auth/register          → register a new account
 *   POST /api/v1/auth/login             → authenticate and receive tokens
 *   POST /api/v1/auth/refresh           → exchange refresh token for new pair
 *   POST /api/v1/auth/logout            → revoke refresh token + clear cookies
 *   POST /api/v1/auth/logout-all        → revoke ALL refresh tokens + clear cookies
 *   POST /api/v1/auth/change-password   → authed-user-only password rotation
 * </pre>
 *
 * <p>There is intentionally <b>no</b> forgot-password / reset-token flow.
 * The only way to rotate a password is the {@code /change-password} endpoint
 * which requires an authenticated session and re-verifies the current password.
 */
@Slf4j
@RestController
@RequestMapping("/api/v1/auth")
@RequiredArgsConstructor
public class AuthController {

    private final AuthService authService;
    private final ak.dev.nibras.app.user.service.password.PasswordResetService passwordResetService;

    @PostMapping("/register")
    public ResponseEntity<AuthResponse> register(
            @Valid @RequestBody AuthRequests.RegisterRequest request,
            HttpServletResponse response) {

        log.info("POST /api/v1/auth/register — email='{}'", request.email());
        AuthResponse authResponse = authService.register(request, response);
        return ResponseEntity.status(201).body(authResponse);
    }

    @PostMapping("/login")
    public ResponseEntity<AuthResponse> login(
            @Valid @RequestBody AuthRequests.LoginRequest request,
            HttpServletResponse response) {

        // A phone number can be the identifier: never write it to the log.
        String ident = request.username();
        boolean phoneLike = ident != null && ident.trim().matches("^(\\+|00)?[0-9\\s().-]{7,}$");
        log.info("POST /api/v1/auth/login — identifier={}", phoneLike ? "<phone>" : "'" + ident + "'");
        return ResponseEntity.ok(authService.login(request, response));
    }

    /**
     * Second leg of a two-factor login. Send back the {@code mfaToken} from the
     * {@code /login} response together with the 6-digit authenticator code — or
     * a single-use recovery code when the authenticator is unavailable. Returns
     * the ordinary token pair on success.
     */
    @PostMapping("/login/2fa")
    public ResponseEntity<AuthResponse> loginTwoFactor(
            @Valid @RequestBody AuthRequests.TwoFactorLoginRequest request,
            HttpServletResponse response) {

        log.info("POST /api/v1/auth/login/2fa");
        return ResponseEntity.ok(authService.loginTwoFactor(request, response));
    }

    @PostMapping("/refresh")
    public ResponseEntity<AuthResponse> refreshToken(
            @RequestBody(required = false) AuthRequests.RefreshTokenRequest request,
            HttpServletRequest httpRequest,
            HttpServletResponse httpResponse) {

        log.debug("POST /api/v1/auth/refresh");
        return ResponseEntity.ok(
                authService.refreshToken(request, httpRequest, httpResponse));
    }

    @PostMapping("/logout")
    @PreAuthorize("isAuthenticated()")
    public ResponseEntity<Void> logout(
            @RequestBody(required = false) AuthRequests.LogoutRequest request,
            HttpServletRequest httpRequest,
            HttpServletResponse httpResponse) {

        log.info("POST /api/v1/auth/logout");
        authService.logout(
                request != null ? request : new AuthRequests.LogoutRequest(null),
                httpRequest, httpResponse);
        return ResponseEntity.ok().build();
    }

    @PostMapping("/logout-all")
    @PreAuthorize("isAuthenticated()")
    public ResponseEntity<Void> logoutAll(HttpServletResponse httpResponse) {

        log.info("POST /api/v1/auth/logout-all");
        authService.logoutAll(httpResponse);
        return ResponseEntity.ok().build();
    }

    /**
     * Authed-user password rotation.
     *
     * <p>The caller must already be logged in and must re-supply their current
     * password. On success: every refresh token for this user is revoked
     * (including the caller's old one), then a fresh access/refresh pair is
     * issued in the response body and HttpOnly cookies. The caller stays
     * logged in on this device; every other device is forced to log in again
     * with the new password.</p>
     *
     * <p>A member who has forgotten the password uses
     * {@code POST /password/forgot} and {@code POST /password/reset} instead.</p>
     */
    /**
     * Forgot password, step 1: e-mails a 6-digit code (valid 15 minutes) if an
     * active account uses the address. The answer is the same either way.
     */
    @PostMapping("/password/forgot")
    public ResponseEntity<java.util.Map<String, String>> forgotPassword(
            @Valid @RequestBody AuthRequests.ForgotPasswordRequest request,
            jakarta.servlet.http.HttpServletRequest httpRequest) {
        String fwd = httpRequest.getHeader("X-Forwarded-For");
        String ip = fwd != null && !fwd.isBlank() ? fwd.split(",")[0].trim() : httpRequest.getRemoteAddr();
        passwordResetService.requestReset(request.email(), ip);
        return ResponseEntity.accepted().body(java.util.Map.of("message",
                "If an account uses this address, a code to reset the password has been sent to it."));
    }

    /**
     * Forgot password, step 2: redeems the code, sets the new password and
     * signs the account out on every device.
     */
    @PostMapping("/password/reset")
    public ResponseEntity<Void> resetPassword(@Valid @RequestBody AuthRequests.ResetPasswordRequest request) {
        passwordResetService.reset(request.email(), request.code(), request.newPassword());
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/change-password")
    @PreAuthorize("isAuthenticated()")
    public ResponseEntity<AuthResponse> changePassword(
            @Valid @RequestBody AuthRequests.ChangePasswordRequest request,
            HttpServletResponse response) {

        log.info("POST /api/v1/auth/change-password");
        return ResponseEntity.ok(authService.changePassword(request, response));
    }
}
