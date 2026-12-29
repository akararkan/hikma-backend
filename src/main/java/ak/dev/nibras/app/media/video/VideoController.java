package ak.dev.nibras.app.media.video;

import ak.dev.nibras.app.media.enums.MediaTier;
import ak.dev.nibras.app.media.video.VideoModel.Status;
import ak.dev.nibras.app.security.SecurityUtils;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.util.Map;
import java.util.UUID;

/**
 * The video pipeline's public contract (spec §10.1) — additive: nothing existing moves.
 *
 * <pre>
 * POST /api/v1/media/videos/upload-url      413 VIDEO_TOO_LARGE above the limit; else presigned PUT (exact Content-Length) + videoId
 * POST /api/v1/media/videos/{id}/complete   202 Accepted; verifies the ACTUAL stored size; oversize → object deleted, 413
 * GET  /api/v1/media/videos/{id}            status, progress / ETA, renditions, hls / mp4 / poster urls
 * POST /api/v1/media/videos/{id}/view       counts a qualified view (feeds AV1 promotion)
 * GET  /api/v1/media/videos/limits          the limit the client should pre-check against
 * </pre>
 */
@RestController
@RequestMapping("/api/v1/media/videos")
@PreAuthorize("isAuthenticated()")
public class VideoController {

    private final VideoService service;
    private final VideoProperties props;

    public VideoController(VideoService service, VideoProperties props) { this.service = service; this.props = props; }

    @GetMapping("/limits")
    public Map<String, Object> limits(@RequestParam(defaultValue = "post") String useCase) {
        long max = props.maxUploadBytesFor(useCase);
        Integer dur = props.maxDurationSFor(useCase);
        Map<String, Object> m = new java.util.LinkedHashMap<>();
        m.put("enforced", props.getLimits().isEnforce());
        m.put("maxBytes", max);
        m.put("maxDisplay", VideoLimits.humanMb(max));
        m.put("maxDurationSeconds", dur);
        m.put("pipelineMode", props.getMode());
        return m;
    }

    @PostMapping("/upload-url")
    public VideoService.UploadUrlResponse uploadUrl(@RequestBody VideoService.UploadUrlRequest req,
                                                    @RequestHeader(value = "X-Media-Tier", required = false) String tier) {
        return service.uploadUrl(SecurityUtils.requireCurrentUserId(), req, MediaTier.parse(tier));
    }

    @PostMapping("/{id}/complete")
    public ResponseEntity<Map<String, Object>> complete(@PathVariable UUID id) {
        Status s = service.complete(SecurityUtils.requireCurrentUserId(), id);
        return ResponseEntity.status(HttpStatus.ACCEPTED).body(Map.of("id", id, "status", s.name()));
    }

    @GetMapping("/{id}")
    public VideoService.StatusView get(@PathVariable UUID id) {
        return service.status(SecurityUtils.requireCurrentUserId(), id);
    }

    @PostMapping("/{id}/view")
    public ResponseEntity<Void> view(@PathVariable UUID id) {
        service.recordView(id);
        return ResponseEntity.noContent().build();
    }
}
