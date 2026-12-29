package ak.dev.nibras.app.user.service.impl;

import ak.dev.nibras.app.common.enums.AuditAction;
import ak.dev.nibras.app.common.exception.DuplicateResourceException;
import ak.dev.nibras.app.common.exception.UnauthorizedException;
import ak.dev.nibras.app.common.messages.AuthMessages;
import ak.dev.nibras.app.common.messages.SecurityMessages;
import ak.dev.nibras.app.security.SecurityUtils;
import ak.dev.nibras.app.security.jwt.JwtCookieUtil;
import ak.dev.nibras.app.security.jwt.JwtTokenProvider;
import ak.dev.nibras.app.user.dto.request.AuthRequests;
import ak.dev.nibras.app.user.dto.response.AuthResponse;
import ak.dev.nibras.app.user.dto.response.UserResponse;
import ak.dev.nibras.app.user.entity.RefreshToken;
import ak.dev.nibras.app.user.entity.User;
import ak.dev.nibras.app.user.mapper.UserMapper;
import ak.dev.nibras.app.user.entity.UserProfile;
import ak.dev.nibras.app.user.repository.RefreshTokenRepository;
import ak.dev.nibras.app.user.repository.UserProfileRepository;
import ak.dev.nibras.app.user.repository.UserRepository;
import ak.dev.nibras.app.user.service.AuthService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.Map;
import java.util.UUID;

/**
 * Handles registration, login, token refresh, and logout.
 *
 * <h3>Token delivery</h3>
 * Tokens are delivered via <b>two channels simultaneously</b>:
 * <ul>
 *   <li><b>HttpOnly cookies</b> — for browser clients (auto-sent on every request)</li>
 *   <li><b>JSON response body</b> — for mobile/API clients using Authorization header</li>
 * </ul>
 *
 * <h3>Refresh token rotation</h3>
 * Every refresh rotates: old token is revoked, new pair is issued.
 * If a revoked token is reused, ALL sessions are terminated (security measure).
 */
@Slf4j
@Service
@RequiredArgsConstructor
@Transactional
public class AuthServiceImpl implements AuthService {

    private final AuthenticationManager   authenticationManager;
    private final JwtTokenProvider        jwtTokenProvider;
    private final JwtCookieUtil           jwtCookieUtil;
    /** CH1: ends live locations / removes chat files on account events (its own dependencies are lazy). */
    private final ak.dev.nibras.app.chat.attachments.ChatMediaLifecycle chatMediaLifecycle;
    private final UserRepository          userRepository;
    private final UserProfileRepository   profileRepository;
    private final RefreshTokenRepository  refreshTokenRepository;
    private final PasswordEncoder         passwordEncoder;
    private final UserMapper              userMapper;
    private final ak.dev.nibras.app.user.search.service.UserSearchService userSearch;
    private final ak.dev.nibras.app.user.service.UserProvisioningService provisioningService;
    private final ak.dev.nibras.app.security.login.service.LoginEventService loginEventService;
    private final ak.dev.nibras.app.security.session.SessionDenylist sessionDenylist;
    private final ak.dev.nibras.app.security.twofa.service.TwoFactorService twoFactorService;
    private final ak.dev.nibras.app.security.twofa.service.RecoveryCodeService recoveryCodeService;
    private final ak.dev.nibras.app.security.twofa.service.MfaChallengeStore mfaChallengeStore;
    private final ak.dev.nibras.app.security.twofa.TwoFaProperties twoFaProperties;
    private final ak.dev.nibras.app.security.email.EmailVerificationService emailVerificationService;
    private final ak.dev.nibras.app.signup.PhoneLoginResolver phoneLoginResolver;
    /** Text moderation v2 (optional): checks the names of an old-style registration before the account exists. Absent or mode off = nothing changes. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private ak.dev.nibras.app.moderation.text.service.ProfileTextGate textGate;

    // ══════════════════════════════════════════════════════════════════════════
    //  REGISTER
    // ══════════════════════════════════════════════════════════════════════════

    @Override
    public AuthResponse register(AuthRequests.RegisterRequest request,
                                  HttpServletResponse response) {
        log.info("Registration attempt — email='{}', username='{}'",
                request.email(), request.username());

        if (textGate != null) {
            textGate.checkAnonymousName("display_name", "register", request.fname());
            textGate.checkAnonymousName("display_name", "register", request.lname());
            textGate.checkAnonymousName("username", "register", request.username());
        }

        // Shared provisioning path — identical mechanics for self-signup and
        // admin-create. Self-signup grants USER; ADMIN is only ever granted
        // by an existing ADMIN (with step-up), never by the signup path.
        User user = provisioningService.provision(
                new ak.dev.nibras.app.user.service.UserProvisioningService.ProvisionCommand(
                        request.fname(), request.lname(), request.username(), request.email(),
                        request.password(), ak.dev.nibras.app.user.enums.Role.USER,
                        true, false, "User registered"));

        log.info("User registered — id={}, email='{}'", user.getId(), user.getEmail());

        // Send the verification code straight away, so a new account arrives with
        // one already in the inbox instead of needing a second trip through
        // Settings. Best-effort by design: a mail or rate-limit failure must not
        // fail a registration that has already succeeded — the user can always
        // resend from Settings → Security.
        try {
            emailVerificationService.requestVerification(user.getId(), null);
        } catch (RuntimeException ex) {
            log.warn("[REGISTER] verification code not sent for id={}: {}", user.getId(), ex.getMessage());
        }

        return issueTokenPair(user, response);
    }

    // ══════════════════════════════════════════════════════════════════════════
    //  LOGIN
    // ══════════════════════════════════════════════════════════════════════════

    @Override
    public AuthResponse login(AuthRequests.LoginRequest request,
                              HttpServletResponse response) {
        log.info("Login attempt");
        // A phone number written in full international form ("+964…") signs in as the account behind it; the password is still required.
        String typed = request.username();
        String resolved = phoneLoginResolver.resolve(typed);
        boolean viaPhone = typed != null && !typed.equals(resolved);
        request = new AuthRequests.LoginRequest(resolved, request.password());

        // Spring's pre-checks (locked / disabled) run BEFORE the password is compared. For a phone number that would tell anyone who knows the
        // number that an account exists and is suspended. So the password is checked first; a wrong one gets the same answer as an unknown user.
        if (viaPhone && !passwordMatchesAccount(request.username(), request.password())) {
            recordLoginEvent(resolveUserId(request.username()), "PASSWORD", "FAILED");
            throw new org.springframework.security.authentication.BadCredentialsException("Bad credentials");
        }

        Authentication authentication;
        try {
            authentication = authenticateWithFallback(request.username(), request.password());
        } catch (org.springframework.security.core.AuthenticationException authEx) {
            recordLoginEvent(resolveUserId(request.username()), "PASSWORD", "FAILED");
            if (authEx instanceof org.springframework.security.authentication.LockedException) {
                explainSuspension(request);
            }
            throw authEx;
        }

        User user = (User) authentication.getPrincipal();

        // Second factor: a correct password is only the first half of the login
        // for a 2FA-protected account. Nothing is issued here — no session, no
        // cookies, no user payload, and last-login/new-device bookkeeping is
        // deferred to loginTwoFactor so an unfinished login leaves no trace of
        // success.
        if (user.isTwoFactorEnabled()) {
            long ttlMs = twoFaProperties.getChallengeTtlSeconds() * 1000L;
            String challenge = jwtTokenProvider.generateMfaChallengeToken(user, ttlMs);
            mfaChallengeStore.issue(jwtTokenProvider.getJtiFromToken(challenge),
                    java.time.Duration.ofSeconds(twoFaProperties.getChallengeTtlSeconds()));
            recordLoginEvent(user.getId(), "PASSWORD", "MFA_REQUIRED");
            log.info("Login awaiting second factor — id={}", user.getId());
            return AuthResponse.ofMfaChallenge(challenge, twoFaProperties.getChallengeTtlSeconds());
        }

        return completeLogin(user, response, "PASSWORD");
    }

    /**
     * Sign-up hashes the NFKC form of the password (SignupRules.normalizePassword); older accounts hash the password exactly as typed. So the
     * password is tried as typed first, and only when that is a plain "wrong password" and the NFKC form differs, the NFKC form is tried.
     */
    Authentication authenticateWithFallback(String username, String password) {
        try {
            return authenticationManager.authenticate(new UsernamePasswordAuthenticationToken(username, password));
        } catch (org.springframework.security.authentication.BadCredentialsException first) {
            String normalized = password == null ? null : ak.dev.nibras.app.signup.rules.SignupRules.normalizePassword(password);
            if (normalized == null || normalized.equals(password)) throw first;
            return authenticationManager.authenticate(new UsernamePasswordAuthenticationToken(username, normalized));
        }
    }

    /** True when the account with this username exists and the password (as typed, or in NFKC form) is its password. No pre-checks, no side effects. */
    boolean passwordMatchesAccount(String username, String password) {
        if (username == null || password == null) return false;
        User user;
        try {
            user = userRepository.findByUsernameAndDeletedAtIsNull(username).orElse(null);
        } catch (RuntimeException e) {
            return false;
        }
        // Compare against a real hash even when there is no such account, so the two cases take about the same time.
        String hash = user == null ? dummyHash() : user.getPassword();
        if (hash == null) return false;
        boolean ok = passwordEncoder.matches(password, hash);
        if (!ok) {
            String normalized = ak.dev.nibras.app.signup.rules.SignupRules.normalizePassword(password);
            if (!normalized.equals(password)) ok = passwordEncoder.matches(normalized, hash);
        }
        return ok && user != null;
    }

    private volatile String dummyHash;

    /** A hash made by the live encoder (same cost) of a random value: only used to spend the same time when there is no account. */
    private String dummyHash() {
        String h = dummyHash;
        if (h == null) {
            h = passwordEncoder.encode(java.util.UUID.randomUUID().toString());
            dummyHash = h;
        }
        return h;
    }

    @Override
    public AuthResponse loginTwoFactor(AuthRequests.TwoFactorLoginRequest request,
                                       HttpServletResponse response) {
        String token = request.mfaToken();
        if (!jwtTokenProvider.validateToken(token)
                || !"MFA_CHALLENGE".equals(jwtTokenProvider.getTokenType(token))) {
            throw new UnauthorizedException(
                    SecurityMessages.MFA_CHALLENGE_INVALID_MSG, SecurityMessages.MFA_CHALLENGE_INVALID);
        }
        String jti = jwtTokenProvider.getJtiFromToken(token);
        UUID userId = jwtTokenProvider.getUserIdFromToken(token);

        // Count the try BEFORE verifying — a wrong guess must cost an attempt
        // even if the request dies mid-flight, and blowing the ceiling burns the
        // challenge outright.
        mfaChallengeStore.registerAttempt(jti, twoFaProperties.getMaxChallengeAttempts());

        User user = userRepository.findById(userId)
                .filter(u -> u.getDeletedAt() == null && u.isEnabled() && u.isAccountNonLocked())
                .orElseThrow(() -> new UnauthorizedException(
                        SecurityMessages.MFA_CHALLENGE_INVALID_MSG, SecurityMessages.MFA_CHALLENGE_INVALID));

        // The enabled-check also covers 2FA being switched off while this
        // challenge was in flight: the password already cleared, so the login
        // completes rather than dead-ending on a factor that no longer exists.
        String method = "PASSWORD+TOTP";
        if (user.isTwoFactorEnabled()) {
            if (twoFactorService.verifyCode(userId, request.code())) {
                method = "PASSWORD+TOTP";
            } else if (recoveryCodeService.consume(userId, request.code())) {
                // Recovery codes are the way back in when the authenticator is
                // gone; each one burns on use. Kept ≤ 20 chars — login_events
                // .method is varchar(20) and the write is best-effort, so an
                // overlong value would silently lose the audit row for the most
                // sensitive login type there is.
                method = "PASSWORD+RECOVERY";
                log.warn("Recovery code redeemed at login — id={}, remaining={}",
                        userId, recoveryCodeService.remaining(userId));
            } else {
                recordLoginEvent(userId, "PASSWORD+2FA", "FAILED");
                throw new UnauthorizedException(
                        SecurityMessages.MFA_CODE_INVALID_MSG, SecurityMessages.MFA_CODE_INVALID);
            }
        }

        // Burn the challenge before minting anything: whoever wins this delete is
        // the only caller that gets a session out of it.
        mfaChallengeStore.consume(jti);

        return completeLogin(user, response, method);
    }

    /**
     * The shared tail of every successful login: last-login stamp, audit row,
     * login_events + new-device alert, then the token pair. Reached only once
     * <em>all</em> required factors have cleared.
     */
    private AuthResponse completeLogin(User user, HttpServletResponse response, String method) {
        // One write: the stamp travels with the audit columns. (A separate
        // "UPDATE … SET last_login_at" followed by save(user) would be undone by
        // the save, which writes the whole row from this object.)
        user.setLastLoginAt(LocalDateTime.now());
        user.audit(AuditAction.LOGIN, "User logged in");
        userRepository.save(user);

        // login_events writer — was never wired anywhere, leaving the table
        // permanently empty. Success path also fires the new-IP alert.
        try {
            loginEventService.recordSuccessAndAlertIfNew(
                    user.getId(), currentIp(), currentUserAgent(), method);
        } catch (Exception e) {
            log.debug("login_events write failed (non-fatal): {}", e.getMessage());
        }

        log.info("Login successful — id={}, email='{}', method={}",
                user.getId(), user.getEmail(), method);

        return issueTokenPair(user, response);
    }
    // ══════════════════════════════════════════════════════════════════════════
    //  REFRESH TOKEN
    // ══════════════════════════════════════════════════════════════════════════

    @Override
    public AuthResponse refreshToken(AuthRequests.RefreshTokenRequest request,
                                      HttpServletRequest httpRequest,
                                      HttpServletResponse httpResponse) {
        log.debug("Token refresh attempt");

        // ── Resolve refresh token: body first, then cookie ──
        String rawToken = request != null && request.refreshToken() != null
                ? request.refreshToken()
                : jwtCookieUtil.getRefreshTokenFromCookie(httpRequest).orElse(null);

        if (rawToken == null || rawToken.isBlank()) {
            log.warn("Token refresh rejected — no refresh token provided");
            throw new UnauthorizedException(
                    AuthMessages.AUTH_REFRESH_TOKEN_MISSING_MSG,
                    AuthMessages.AUTH_REFRESH_TOKEN_MISSING);
        }

        // ── Validate JWT structure ──
        if (!jwtTokenProvider.validateToken(rawToken)) {
            log.warn("Token refresh rejected — JWT validation failed");
            throw new UnauthorizedException(
                    AuthMessages.AUTH_REFRESH_TOKEN_INVALID_MSG,
                    AuthMessages.AUTH_REFRESH_TOKEN_INVALID);
        }

        // ── Ensure it's a REFRESH token ──
        String tokenType = jwtTokenProvider.getTokenType(rawToken);
        if (!"REFRESH".equals(tokenType)) {
            log.warn("Token refresh rejected — wrong token type '{}'", tokenType);
            throw new UnauthorizedException(
                    AuthMessages.AUTH_WRONG_TOKEN_TYPE_MSG,
                    AuthMessages.AUTH_WRONG_TOKEN_TYPE,
                    Map.of("providedType", String.valueOf(tokenType), "expectedType", "REFRESH"));
        }

        // ── Look up persisted token ──
        RefreshToken storedToken = refreshTokenRepository.findByToken(rawToken)
                .orElseThrow(() -> {
                    log.warn("Token refresh rejected — not found in database");
                    return new UnauthorizedException(
                            AuthMessages.AUTH_REFRESH_TOKEN_NOT_FOUND_MSG,
                            AuthMessages.AUTH_REFRESH_TOKEN_NOT_FOUND);
                });

        // ── Reuse detection ──
        if (storedToken.isRevoked()) {
            log.error("SECURITY: Revoked refresh token reuse detected for user [{}]. " +
                      "Revoking ALL sessions.", storedToken.getUser().getId());
            refreshTokenRepository.revokeAllForUser(storedToken.getUser().getId());
            jwtCookieUtil.clearAllTokenCookies(httpResponse);
            throw new UnauthorizedException(
                    AuthMessages.AUTH_REFRESH_TOKEN_REUSED_MSG,
                    AuthMessages.AUTH_REFRESH_TOKEN_REUSED);
        }

        if (storedToken.isExpired()) {
            log.warn("Token refresh rejected — stored token expired for user [{}]",
                    storedToken.getUser().getId());
            throw new UnauthorizedException(
                    AuthMessages.AUTH_REFRESH_TOKEN_EXPIRED_MSG,
                    AuthMessages.AUTH_REFRESH_TOKEN_EXPIRED);
        }

        // ── Rotate: revoke old, issue new pair ──
        storedToken.setRevoked(true);
        refreshTokenRepository.save(storedToken);

        User user = storedToken.getUser();
        user.audit(AuditAction.TOKEN_REFRESH, "Token refreshed");
        userRepository.save(user);

        log.info("Token refreshed for user [{}]", user.getId());

        // Session continuity: the rotated pair keeps the old row's sid so the
        // device stays one revocable session across rotations.
        UUID sid = storedToken.getSid() != null ? storedToken.getSid() : UUID.randomUUID();
        String newAccess  = jwtTokenProvider.generateAccessToken(user, sid);
        String newRefresh = jwtTokenProvider.generateRefreshToken(user);
        persistRefreshToken(user, newRefresh, sid);

        recordLoginEvent(user.getId(), "REFRESH", "SUCCESS");

        // Set cookies
        jwtCookieUtil.addAccessTokenCookie(httpResponse, newAccess);
        jwtCookieUtil.addRefreshTokenCookie(httpResponse, newRefresh);

        return AuthResponse.ofRefresh(
                newAccess, newRefresh, jwtTokenProvider.getAccessTokenExpirationMs());
    }

    // ══════════════════════════════════════════════════════════════════════════
    //  LOGOUT
    // ══════════════════════════════════════════════════════════════════════════

    @Override
    public void logout(AuthRequests.LogoutRequest request,
                       HttpServletRequest httpRequest,
                       HttpServletResponse httpResponse) {

        // Resolve refresh token from body or cookie
        String refreshToken = request != null && request.refreshToken() != null
                ? request.refreshToken()
                : jwtCookieUtil.getRefreshTokenFromCookie(httpRequest).orElse(null);

        if (refreshToken != null && !refreshToken.isBlank()) {
            log.info("Logout — revoking refresh token");
            // Deny the session id too, so the paired access token dies with
            // the refresh token instead of surviving until expiry.
            refreshTokenRepository.findByToken(refreshToken)
                    .map(RefreshToken::getSid)
                    .ifPresent(sid -> sessionDenylist.deny(sid, null));
            refreshTokenRepository.revokeByToken(refreshToken);
        }

        // Clear cookies
        jwtCookieUtil.clearAllTokenCookies(httpResponse);

        UUID userId = SecurityUtils.getCurrentUserId().orElse(null);
        if (userId != null) chatMediaLifecycle.onSignedOut(userId);   // CH1: live locations stop at sign-out
        log.info("Logout completed for user [{}]", userId);
    }

    @Override
    public void logoutAll(HttpServletResponse httpResponse) {
        UUID userId = SecurityUtils.getCurrentUserId()
                .orElseThrow(() -> new UnauthorizedException(AuthMessages.AUTH_NOT_AUTHENTICATED_MSG));

        log.info("Logout-all — revoking ALL refresh tokens for user [{}]", userId);
        refreshTokenRepository.revokeAllForUser(userId);
        jwtCookieUtil.clearAllTokenCookies(httpResponse);

        chatMediaLifecycle.onSignedOut(userId);                       // CH1
        log.info("All sessions terminated for user [{}]", userId);
    }

    // ══════════════════════════════════════════════════════════════════════════
    //  CHANGE PASSWORD  (authenticated user only — no reset-token flow)
    // ══════════════════════════════════════════════════════════════════════════

    @Override
    public AuthResponse changePassword(AuthRequests.ChangePasswordRequest request,
                                        HttpServletResponse response) {
        UUID userId = SecurityUtils.getCurrentUserId()
                .orElseThrow(() -> new UnauthorizedException(
                        AuthMessages.AUTH_REQUIRED_MSG, AuthMessages.AUTH_REQUIRED));

        User user = userRepository.findById(userId)
                .orElseThrow(() -> new UnauthorizedException(
                        AuthMessages.USER_NOT_FOUND_MSG, AuthMessages.USER_NOT_FOUND));

        // 1) Re-verify the CURRENT password — defends against session hijack.
        if (!passwordEncoder.matches(request.currentPassword(), user.getPassword())) {
            log.warn("Change-password rejected — wrong current password for user [{}]", userId);
            throw new UnauthorizedException(
                    AuthMessages.AUTH_CURRENT_PASSWORD_INVALID_MSG,
                    AuthMessages.AUTH_CURRENT_PASSWORD_INVALID);
        }

        // 2) Block obvious no-op (encoded compare, not raw — avoids matching by chance).
        if (passwordEncoder.matches(request.newPassword(), user.getPassword())) {
            throw new ak.dev.nibras.app.common.exception.BadRequestException(
                    AuthMessages.AUTH_NEW_PASSWORD_SAME_AS_CURRENT_MSG,
                    AuthMessages.AUTH_NEW_PASSWORD_SAME_AS_CURRENT);
        }

        // 3) Persist the new hash.
        user.setPassword(passwordEncoder.encode(request.newPassword()));
        user.audit(AuditAction.UPDATE, "Password changed");
        userRepository.save(user);

        // 4) Revoke every existing refresh token, then issue a fresh pair to
        //    the caller — they keep their session, every OTHER device is
        //    forced to log in again with the new password.
        refreshTokenRepository.revokeAllForUser(userId);

        log.info("Password changed for user [{}] — all other sessions revoked", userId);

        return issueTokenPair(user, response);
    }

    // ══════════════════════════════════════════════════════════════════════════
    //  INTERNAL HELPERS
    // ══════════════════════════════════════════════════════════════════════════

    @Override
    public AuthResponse startSessionForNewAccount(User user, HttpServletResponse response) {
        return issueTokenPair(user, response);
    }

    private AuthResponse issueTokenPair(User user, HttpServletResponse response) {
        UUID sid = UUID.randomUUID();
        String accessToken  = jwtTokenProvider.generateAccessToken(user, sid);
        String refreshToken = jwtTokenProvider.generateRefreshToken(user);

        persistRefreshToken(user, refreshToken, sid);

        // Set cookies for browser clients
        jwtCookieUtil.addAccessTokenCookie(response, accessToken);
        jwtCookieUtil.addRefreshTokenCookie(response, refreshToken);

        UserResponse userResponse = userMapper.toResponse(user, true);

        log.debug("Token pair issued (body + cookies) for user [{}]", user.getId());

        return AuthResponse.ofTokens(
                accessToken,
                refreshToken,
                jwtTokenProvider.getAccessTokenExpirationMs(),
                userResponse
        );
    }

    private void persistRefreshToken(User user, String rawToken, UUID sid) {
        long refreshMs = jwtTokenProvider.getRefreshTokenExpirationMs();

        String userAgent = currentUserAgent();
        RefreshToken entity = RefreshToken.builder()
                .user(user)
                .token(rawToken)
                .sid(sid)
                .ipAddress(currentIp())
                .userAgent(userAgent)
                .platform(platformOf(userAgent))
                .deviceName(deviceNameOf(userAgent))
                .lastSeenAt(LocalDateTime.now())
                .expiresAt(LocalDateTime.now().plusSeconds(refreshMs / 1000))
                .build();
        entity.audit(AuditAction.CREATE, "Refresh token created");
        refreshTokenRepository.save(entity);

        log.debug("Refresh token persisted for user [{}], sid={}, expires at {}",
                user.getId(), sid, entity.getExpiresAt());
    }

    // ── login_events + session-metadata helpers ─────────────────────────────

    private void recordLoginEvent(UUID userId, String method, String outcome) {
        try {
            // REQUIRES_NEW — these rows document attempts that end in a thrown
            // exception, so they must commit independently of the caller.
            loginEventService.recordIndependent(userId, currentIp(), currentUserAgent(), method, outcome);
        } catch (Exception e) {
            log.debug("login_events write failed (non-fatal): {}", e.getMessage());
        }
    }

    /** Best-effort user resolution for FAILED login rows (nullable by design). */
    /**
     * A suspended account fails as "locked" before the password is even
     * checked. When the password is right, say what happened and until when —
     * the member already received the reason as a notification. With a wrong
     * password nothing more is revealed than for any locked account.
     */
    private void explainSuspension(AuthRequests.LoginRequest request) {
        String id = request.username() == null ? "" : request.username().trim();
        User user = (id.contains("@")
                ? userRepository.findByEmailAndDeletedAtIsNull(id.toLowerCase())
                : userRepository.findByUsernameAndDeletedAtIsNull(id)).orElse(null);
        if (user != null && user.isSuspended() && passwordEncoder.matches(request.password(), user.getPassword())) {
            throw new ak.dev.nibras.app.common.exception.ForbiddenException(
                    "Your account is suspended "
                            + ak.dev.nibras.app.settings.safety.sanction.SanctionPolicy
                                    .describeUntil(user.getSuspendedUntil()) + ".",
                    "AUTH_ACCOUNT_SUSPENDED");
        }
    }

    private UUID resolveUserId(String identifier) {
        if (identifier == null || identifier.isBlank()) return null;
        try {
            return (identifier.contains("@")
                    ? userRepository.findByEmailAndDeletedAtIsNull(identifier)
                    : userRepository.findByUsernameAndDeletedAtIsNull(identifier))
                    .map(User::getId).orElse(null);
        } catch (Exception e) {
            return null;
        }
    }

    private static String currentIp() {
        HttpServletRequest req = currentRequest();
        if (req == null) return null;
        String ip = req.getHeader("X-Forwarded-For");
        if (ip != null && !ip.isBlank()) return ip.split(",")[0].trim();
        ip = req.getHeader("X-Real-IP");
        if (ip != null && !ip.isBlank()) return ip.trim();
        return req.getRemoteAddr();
    }

    private static String currentUserAgent() {
        HttpServletRequest req = currentRequest();
        if (req == null) return null;
        String ua = req.getHeader("User-Agent");
        return ua != null && ua.length() > 400 ? ua.substring(0, 400) : ua;
    }

    private static HttpServletRequest currentRequest() {
        try {
            var attrs = org.springframework.web.context.request.RequestContextHolder.getRequestAttributes();
            if (attrs instanceof org.springframework.web.context.request.ServletRequestAttributes sra) {
                return sra.getRequest();
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    private static String platformOf(String ua) {
        if (ua == null) return null;
        String lower = ua.toLowerCase();
        if (lower.contains("android")) return "android";
        if (lower.contains("iphone") || lower.contains("ipad") || lower.contains("ios")) return "ios";
        if (lower.contains("windows") || lower.contains("macintosh") || lower.contains("linux")) return "desktop";
        return "web";
    }

    private static String deviceNameOf(String ua) {
        if (ua == null) return null;
        String browser = "Browser";
        String lower = ua.toLowerCase();
        if (lower.contains("edg/")) browser = "Edge";
        else if (lower.contains("chrome/")) browser = "Chrome";
        else if (lower.contains("safari/") && !lower.contains("chrome/")) browser = "Safari";
        else if (lower.contains("firefox/")) browser = "Firefox";
        String os = "Unknown OS";
        if (lower.contains("windows")) os = "Windows";
        else if (lower.contains("macintosh")) os = "macOS";
        else if (lower.contains("android")) os = "Android";
        else if (lower.contains("iphone") || lower.contains("ipad")) os = "iOS";
        else if (lower.contains("linux")) os = "Linux";
        String name = browser + " on " + os;
        return name.length() > 120 ? name.substring(0, 120) : name;
    }
}
