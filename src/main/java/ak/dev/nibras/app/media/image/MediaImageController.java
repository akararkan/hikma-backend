package ak.dev.nibras.app.media.image;

import ak.dev.nibras.app.media.enums.MediaTier;
import ak.dev.nibras.app.media.image.ImageModel.Status;
import ak.dev.nibras.app.security.SecurityUtils;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

import java.util.Map;
import java.util.UUID;

/**
 * The image pipeline's public contract (spec §13.1) — additive: nothing existing moves.
 *
 * <pre>
 * POST /api/v1/media/images/upload-url       presigned PUT to the private original + imageId
 * POST /api/v1/media/images/{id}/complete    202 Accepted; verifies the upload, queues the job
 * GET  /api/v1/media/images/{id}             status, placeholder, width / height, variants[sources]
 * GET  /api/v1/media/images/{id}/original    short-lived signed URL — owner or staff only
 * </pre>
 */
@RestController
@RequestMapping("/api/v1/media/images")
@PreAuthorize("isAuthenticated()")
public class MediaImageController {

    private final ImageOptimizationService service;
    private final ImageViewService views;

    public MediaImageController(ImageOptimizationService service, ImageViewService views) {
        this.service = service; this.views = views;
    }

    @PostMapping("/upload-url")
    public ImageOptimizationService.UploadUrlResponse uploadUrl(
            @RequestBody ImageOptimizationService.UploadUrlRequest req,
            @RequestHeader(value = "X-Media-Tier", required = false) String tier) {
        return service.uploadUrl(SecurityUtils.requireCurrentUserId(), req, MediaTier.parse(tier));
    }

    @PostMapping("/{id}/complete")
    public ResponseEntity<Map<String, Object>> complete(@PathVariable UUID id) {
        Status s = service.complete(SecurityUtils.requireCurrentUserId(), id);
        return ResponseEntity.status(HttpStatus.ACCEPTED).body(Map.of("id", id, "status", s.name()));
    }

    @GetMapping("/{id}")
    public ImageViewService.ImageView get(@PathVariable UUID id, Authentication auth) {
        return views.view(id, SecurityUtils.requireCurrentUserId(), staff(auth));
    }

    @GetMapping("/{id}/original")
    public Map<String, Object> original(@PathVariable UUID id, Authentication auth) {
        return Map.of("url", views.originalUrl(id, SecurityUtils.requireCurrentUserId(), staff(auth), 5), "expiresInSeconds", 300);
    }

    static boolean staff(Authentication auth) {
        return auth != null && auth.getAuthorities().stream().anyMatch(a ->
                a.getAuthority().equals("ROLE_ADMIN"));
    }
}
