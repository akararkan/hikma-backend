package ak.dev.nibras.app.media.video;

import ak.dev.nibras.app.security.SecurityUtils;
import org.springframework.core.io.InputStreamResource;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * BF3: staff caption management for ANY video (the owner endpoints only serve the owner). ADMIN and MODERATOR; every
 * change needs a reason and is written to the audit log ({@code resourceType=VIDEO_CAPTION}).
 *
 * <pre>
 * GET    /api/v1/admin/media/videos/{id}/captions                 tracks with who wrote them
 * GET    /api/v1/admin/media/videos/{id}/captions/{lang}          the raw WebVTT, as a download (never rendered)
 * DELETE /api/v1/admin/media/videos/{id}/captions/{lang}?reason=…   takedown, reason (≥5 chars) mandatory, audited
 * </pre>
 */
@RestController
@RequestMapping("/api/v1/admin/media/videos/{id}/captions")
@PreAuthorize("hasRole('ADMIN')")
public class VideoCaptionAdminController {

    private final VideoCaptionService captions;

    public VideoCaptionAdminController(VideoCaptionService captions) { this.captions = captions; }

    @GetMapping
    public List<VideoCaptionService.StaffCaptionView> list(@PathVariable UUID id) {
        return captions.staffList(id);
    }

    @GetMapping("/{lang}")
    public ResponseEntity<InputStreamResource> read(@PathVariable UUID id, @PathVariable String lang) {
        String l = VideoCaptionService.lang(lang);
        return ResponseEntity.ok()
                .contentType(MediaType.parseMediaType("text/vtt;charset=UTF-8"))
                .cacheControl(CacheControl.noStore())
                .header("X-Content-Type-Options", "nosniff")
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + id + "-" + l + ".vtt\"")
                .body(new InputStreamResource(captions.staffOpen(id, l)));
    }

    @DeleteMapping("/{lang}")
    public Map<String, Object> delete(@PathVariable UUID id, @PathVariable String lang, @RequestParam(required = false) String reason) {
        boolean existed = captions.staffDelete(SecurityUtils.requireCurrentUserId(), id, lang,
                ak.dev.nibras.app.common.security.ContentAccessPolicy.requireTakedownReason(reason));
        return Map.of("videoId", id, "language", VideoCaptionService.lang(lang), "deleted", existed);
    }
}
