package ak.dev.nibras.app.sharing;

import ak.dev.nibras.app.notify.NotificationFeatureGuard;
import ak.dev.nibras.app.notify.NscErrors;
import ak.dev.nibras.app.security.SecurityUtils;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.util.UUID;

/** {@code /api/v1/share/*} and {@code /api/v1/links/{token}} — contract §5. */
@RestController
@RequiredArgsConstructor
public class ShareController {

    private final ShareService service;
    private final NotificationFeatureGuard guard;

    private static ShareContentType type(String raw) {
        return ShareContentType.parse(raw).orElseThrow(() -> NscErrors.badRequest(NscErrors.SHARE_NOT_ALLOWED, NscErrors.SHARE_NOT_ALLOWED_MSG));
    }

    @GetMapping("/api/v1/share/options")
    @PreAuthorize("isAuthenticated()")
    public ShareService.OptionsResponse options(@RequestParam String type, @RequestParam String id) {
        guard.requireShare();
        return service.options(SecurityUtils.requireCurrentUserId(), type(type), id);
    }

    @GetMapping("/api/v1/share/suggestions")
    @PreAuthorize("isAuthenticated()")
    public ShareService.Suggestions suggestions(@RequestParam String type, @RequestParam String id,
                                                @RequestParam(required = false) String q,
                                                @RequestParam(defaultValue = "24") int limit) {
        guard.requireShare();
        return service.suggestions(SecurityUtils.requireCurrentUserId(), type(type), id, q, limit);
    }

    @PostMapping("/api/v1/share/send")
    @PreAuthorize("isAuthenticated()")
    public ShareService.SendResponse send(@RequestBody ShareService.SendRequest body) {
        guard.requireShare();
        return service.send(SecurityUtils.requireCurrentUserId(), body);
    }

    public record LinkRequest(String contentType, String contentId) {}

    @PostMapping("/api/v1/share/link")
    @PreAuthorize("isAuthenticated()")
    public ShareService.LinkResponse link(@RequestBody LinkRequest body) {
        guard.requireShare();
        if (body == null) throw NscErrors.badRequest(NscErrors.SHARE_NOT_ALLOWED, NscErrors.SHARE_NOT_ALLOWED_MSG);
        return service.link(SecurityUtils.requireCurrentUserId(), type(body.contentType()), body.contentId());
    }

    @GetMapping("/api/v1/links/{token}")
    public ShareService.ResolveResponse resolve(@PathVariable String token) {
        guard.requireShare();
        UUID viewer = SecurityUtils.getCurrentUserId().orElse(null);
        return service.resolve(token, viewer);
    }

    public record EventRequest(String event, String contentType, String contentId, String channel, String source) {}

    @PostMapping("/api/v1/share/events")
    @PreAuthorize("isAuthenticated()")
    public ResponseEntity<Void> event(@RequestBody EventRequest body) {
        guard.requireShare();
        if (body != null) service.event(SecurityUtils.requireCurrentUserId(), body.event(), body.contentType(), body.contentId(), body.channel(), body.source());
        return ResponseEntity.noContent().build();
    }
}
