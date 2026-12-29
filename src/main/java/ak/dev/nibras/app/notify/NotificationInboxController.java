package ak.dev.nibras.app.notify;

import ak.dev.nibras.app.security.SecurityUtils;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Inbox v2 (contract §2). The legacy {@code NotificationController} keeps every existing path. */
@RestController
@RequestMapping("/api/v1/notifications")
@RequiredArgsConstructor
@PreAuthorize("isAuthenticated()")
public class NotificationInboxController {

    private final NotificationInboxService inbox;
    private final NotificationFeatureGuard guard;

    @GetMapping("/inbox")
    public NotificationInboxService.Page list(@RequestParam(required = false) String cursor,
                                              @RequestParam(defaultValue = "20") int limit,
                                              @RequestParam(defaultValue = "ALL") String filter,
                                              HttpServletRequest request) {
        guard.requireNotifications();
        return inbox.list(SecurityUtils.requireCurrentUserId(), cursor, limit, filter, langOf(request));
    }

    @GetMapping("/unread-count")
    public Map<String, Long> unreadCount() {
        guard.requireNotifications();
        NotificationInboxService.Counts c = inbox.counts(SecurityUtils.requireCurrentUserId());
        return Map.of("unseen", c.unseen(), "unread", c.unread());
    }

    public record IdsRequest(List<UUID> ids) {}

    @PostMapping("/seen")
    public Map<String, Object> seen(@RequestBody IdsRequest body) {
        guard.requireNotifications();
        return inbox.markSeen(SecurityUtils.requireCurrentUserId(), body == null ? null : body.ids());
    }

    @PostMapping("/read")
    public Map<String, Object> read(@RequestBody IdsRequest body) {
        guard.requireNotifications();
        return inbox.markRead(SecurityUtils.requireCurrentUserId(), body == null ? null : body.ids());
    }

    @PostMapping("/read-all")
    public Map<String, Object> readAll() {
        guard.requireNotifications();
        return inbox.readAll(SecurityUtils.requireCurrentUserId());
    }

    public record OpenedRequest(String source) {}

    @PostMapping("/{id}/opened")
    public ResponseEntity<Void> opened(@PathVariable UUID id, @RequestBody(required = false) OpenedRequest body) {
        guard.requireNotifications();
        inbox.opened(SecurityUtils.requireCurrentUserId(), id, body == null ? null : body.source());
        return ResponseEntity.noContent().build();
    }

    /** X-App-Language, then ?lang=, then Accept-Language (contract conventions). */
    static String langOf(HttpServletRequest r) {
        String h = r.getHeader("X-App-Language");
        if (h == null || h.isBlank()) h = r.getParameter("lang");
        if (h == null || h.isBlank()) h = r.getHeader("Accept-Language");
        return PluralRules.lang(h == null ? null : h.split("[,;]")[0]);
    }
}
