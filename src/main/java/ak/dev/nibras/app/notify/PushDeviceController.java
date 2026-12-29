package ak.dev.nibras.app.notify;

import ak.dev.nibras.app.common.cache.RateLimiter;
import ak.dev.nibras.app.security.SecurityUtils;
import ak.dev.nibras.app.settings.notification.entity.PushToken;
import ak.dev.nibras.app.settings.notification.service.PushTokenService;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/** {@code /api/v1/push-devices} — register / refresh / unregister a device (contract §4). Idempotent by token. */
@RestController
@RequestMapping("/api/v1/push-devices")
@RequiredArgsConstructor
@PreAuthorize("isAuthenticated()")
public class PushDeviceController {

    private static final Set<String> PROVIDERS = Set.of("EXPO", "FCM", "APNS");

    private final PushTokenService tokens;
    private final RateLimiter rateLimiter;
    private final NotificationFeatureGuard guard;

    public record RegisterRequest(String provider, String token, String platform, String locale, String appVersion, UUID sid) {}

    public record DeviceView(UUID id, String provider, String platform, String locale, String appVersion, LocalDateTime lastSeenAt) {
        static DeviceView of(PushToken t) {
            return new DeviceView(t.getId(), t.getProvider(), t.getPlatform(), t.getLocale(), t.getAppVersion(), t.getLastSeenAt());
        }
    }

    @PostMapping
    public DeviceView register(@RequestBody RegisterRequest body) {
        guard.requireNotifications();
        UUID me = SecurityUtils.requireCurrentUserId();
        if (body == null || body.token() == null || body.token().isBlank() || body.provider() == null
                || !PROVIDERS.contains(body.provider().trim().toUpperCase()) || body.token().length() > 512) {
            throw NscErrors.badRequest(NscErrors.NOTIFICATION_SETTINGS_INVALID, NscErrors.NOTIFICATION_SETTINGS_INVALID_MSG);
        }
        try {
            rateLimiter.check("push-device", me, 20, Duration.ofMinutes(1));
        } catch (ak.dev.nibras.app.common.exception.RateLimitExceededException e) {
            throw NscErrors.of(HttpStatus.TOO_MANY_REQUESTS, NscErrors.PUSH_DEVICE_RATE_LIMITED, NscErrors.PUSH_DEVICE_RATE_LIMITED_MSG);
        }
        String platform = body.platform() == null ? null : body.platform().trim().toUpperCase();
        String locale = body.locale() == null ? null : PluralRules.lang(body.locale());
        return DeviceView.of(tokens.register(me, body.sid(), body.provider().trim().toUpperCase(), body.token().trim(),
                platform, locale, body.appVersion()));
    }

    @GetMapping
    public List<DeviceView> list() {
        guard.requireNotifications();
        return tokens.list(SecurityUtils.requireCurrentUserId()).stream().map(DeviceView::of).toList();
    }

    @DeleteMapping("/{id}")
    public ResponseEntity<Void> delete(@PathVariable UUID id) {
        guard.requireNotifications();
        tokens.delete(SecurityUtils.requireCurrentUserId(), id);
        return ResponseEntity.noContent().build();
    }
}
