package ak.dev.nibras.app.notify;

import ak.dev.nibras.app.security.SecurityUtils;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** {@code /api/v1/notification-settings} — categories + preferences + pause + muted people (contract §3). */
@RestController
@RequestMapping("/api/v1/notification-settings")
@RequiredArgsConstructor
@PreAuthorize("isAuthenticated()")
public class NotificationSettingsV2Controller {

    private final NotificationSettingsV2Service service;
    private final NotificationFeatureGuard guard;

    @GetMapping
    public NotificationSettingsV2Service.Document get() {
        guard.requireNotifications();
        return service.get(SecurityUtils.requireCurrentUserId());
    }

    @PutMapping
    public NotificationSettingsV2Service.Document put(@RequestBody NotificationSettingsV2Service.UpdateRequest body) {
        guard.requireNotifications();
        return service.update(SecurityUtils.requireCurrentUserId(), body);
    }

    public record PauseRequest(String duration) {}

    @PostMapping("/pause")
    public Map<String, Object> pause(@RequestBody PauseRequest body) {
        guard.requireNotifications();
        LocalDateTime until = service.pause(SecurityUtils.requireCurrentUserId(), body == null ? null : body.duration(), Instant.now());
        java.util.HashMap<String, Object> out = new java.util.HashMap<>();
        out.put("pausedUntil", until);
        return out;
    }

    @GetMapping("/muted-actors")
    public List<NotificationSettingsV2Service.MutedActor> muted() {
        guard.requireNotifications();
        return service.mutedActors(SecurityUtils.requireCurrentUserId());
    }

    public record MuteRequest(UUID userId) {}

    @PostMapping("/muted-actors")
    public ResponseEntity<Void> mute(@RequestBody MuteRequest body) {
        guard.requireNotifications();
        service.muteActor(SecurityUtils.requireCurrentUserId(), body == null ? null : body.userId());
        return ResponseEntity.noContent().build();
    }

    @DeleteMapping("/muted-actors/{userId}")
    public ResponseEntity<Void> unmute(@PathVariable UUID userId) {
        guard.requireNotifications();
        service.unmuteActor(SecurityUtils.requireCurrentUserId(), userId);
        return ResponseEntity.noContent().build();
    }
}
