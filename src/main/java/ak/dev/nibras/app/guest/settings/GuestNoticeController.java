package ak.dev.nibras.app.guest.settings;

import ak.dev.nibras.app.security.SecurityUtils;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * The one-time card "People who aren't signed in can now see your public profile and posts. Change this in Settings".
 * The need is reported in {@code GET /api/v1/me/onboarding} as {@code guestNotice: {needed}}; this closes it.
 */
@RestController
@RequiredArgsConstructor
@PreAuthorize("isAuthenticated()")
public class GuestNoticeController {

    private final GuestSettingsService service;

    /** Idempotent: the first call sets guest_notice_seen_at, later calls change nothing. */
    @PostMapping("/api/v1/me/guest-notice/ack")
    public ResponseEntity<Map<String, Object>> ack() {
        service.ackNotice(SecurityUtils.requireCurrentUserId());
        return ResponseEntity.ok(Map.of("needed", false));
    }
}
