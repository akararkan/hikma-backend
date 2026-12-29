package ak.dev.nibras.app.user.service.password;

import ak.dev.nibras.app.common.cache.RateLimiter;
import ak.dev.nibras.app.common.enums.AuditAction;
import ak.dev.nibras.app.common.exception.BadRequestException;
import ak.dev.nibras.app.email.EmailService;
import ak.dev.nibras.app.security.otp.OtpProperties;
import ak.dev.nibras.app.security.otp.delivery.CodeEmail;
import ak.dev.nibras.app.security.otp.enums.OtpPurpose;
import ak.dev.nibras.app.security.otp.service.OtpService;
import ak.dev.nibras.app.user.entity.User;
import ak.dev.nibras.app.user.repository.RefreshTokenRepository;
import ak.dev.nibras.app.user.repository.UserRepository;
import ak.dev.nibras.app.user.service.NotificationService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Locale;
import java.util.UUID;

/**
 * "Forgot password": a member who cannot sign in proves they own the account's
 * e-mail address with a one-time code, then chooses a new password.
 *
 * <ol>
 *   <li>{@link #requestReset} mails a 6-digit code to the address — if, and
 *       only if, an active account has it. The caller is told the same thing
 *       either way, so the endpoint cannot be used to find out who is
 *       registered.</li>
 *   <li>{@link #reset} redeems the code, stores the new password and signs the
 *       account out everywhere: whoever knew the old password loses access.</li>
 * </ol>
 *
 * <p>The code machinery is {@link OtpService}'s — hashed with a server pepper,
 * held in Redis with a 15-minute life, five attempts, single use, audited in
 * {@code otp_challenges} — under the {@link OtpPurpose#PASSWORD_RESET} purpose,
 * so a code issued for anything else can never reset a password.</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class PasswordResetService {

    static final long TTL_SECONDS = 900;
    private static final long TTL_MINUTES = TTL_SECONDS / 60;

    private final OtpService otpService;
    private final OtpProperties otpProps;
    private final UserRepository users;
    private final RefreshTokenRepository refreshTokens;
    private final PasswordEncoder passwordEncoder;
    private final EmailService emailService;
    private final NotificationService notifications;
    private final RateLimiter rateLimiter;

    /** Sends a reset code if an active account uses {@code rawEmail}. Never says whether one does. */
    @Transactional
    public void requestReset(String rawEmail, String ip) {
        String email = normalize(rawEmail);
        // Limits apply whether or not the address is registered, so they reveal nothing.
        rateLimiter.check("pwreset:email", key("email:" + email),
                otpProps.getResendPerNumberPerHour(), Duration.ofHours(1));
        if (ip != null && !ip.isBlank()) {
            rateLimiter.check("pwreset:ip", key("ip:" + ip), otpProps.getResendPerIpPerHour(), Duration.ofHours(1));
        }

        User user = users.findByEmailAndDeletedAtIsNull(email).orElse(null);
        if (user == null || !user.isEnabled()) {
            log.info("[PASSWORD-RESET] requested for an address with no active account");
            return;
        }

        String code = otpService.issueFor(email, OtpPurpose.PASSWORD_RESET, TTL_SECONDS, ip, null);
        if (!emailService.isEnabled()) {
            // Same convention as e-mail verification: without a mail transport the
            // flow must still be usable in local development.
            log.info("[EMAIL-DEV] to={} code={} purpose=PASSWORD_RESET", email, code);
            return;
        }
        emailService.sendAsync(email, "Reset your Nibras password",
                "Your password reset code is " + code + ". It expires in " + TTL_MINUTES + " minutes. "
                        + "If you did not ask to reset your password, ignore this e-mail; your password stays the same.",
                CodeEmail.html("Reset your password",
                        "Enter this code in the app to choose a new password.", code, TTL_MINUTES));
    }

    /**
     * Redeems a code and sets the new password. Wrong, expired, used or unknown
     * combinations all fail with the same message.
     */
    @Transactional
    public void reset(String rawEmail, String code, String newPassword) {
        String email = normalize(rawEmail);
        otpService.verifyFor(email, code, OtpPurpose.PASSWORD_RESET);

        User user = users.findByEmailAndDeletedAtIsNull(email)
                .filter(User::isEnabled)
                .orElseThrow(() -> new BadRequestException("The code is not valid. Request a new one.",
                        "INVALID_RESET_CODE"));
        if (passwordEncoder.matches(newPassword, user.getPassword())) {
            throw new BadRequestException("Choose a password you have not used for this account.",
                    "PASSWORD_UNCHANGED");
        }

        user.setPassword(passwordEncoder.encode(newPassword));
        user.audit(AuditAction.PASSWORD_CHANGE, "Password reset with an e-mailed code");
        users.save(user);
        refreshTokens.revokeAllForUser(user.getId());
        log.info("[PASSWORD-RESET] password reset for id={}; all sessions revoked", user.getId());

        try {
            notifications.sendSystemNotification(user.getId(), "Your password was changed",
                    "Your password was reset with a code sent to your e-mail. If this was not you, "
                            + "reset it again now and contact support.");
        } catch (Exception e) {
            log.debug("[PASSWORD-RESET] notification skipped: {}", e.getMessage());
        }
    }

    private static String normalize(String email) {
        if (email == null || email.isBlank()) {
            throw new BadRequestException("Enter the e-mail address of your account.", "EMAIL_REQUIRED");
        }
        return email.trim().toLowerCase(Locale.ROOT);
    }

    private static UUID key(String seed) {
        return UUID.nameUUIDFromBytes(("pwreset:" + seed).getBytes(StandardCharsets.UTF_8));
    }
}
