package ak.dev.nibras.app.media.video;

import ak.dev.nibras.app.security.SecurityUtils;
import org.springframework.core.io.InputStreamResource;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.time.Duration;
import java.util.List;
import java.util.UUID;

/**
 * Caption tracks of a video (docs/media/VIDEO_COMPRESSION.md §captions). Upload with {@code PUT …/captions/{lang}} and a
 * {@code text/vtt} (or {@code text/plain}) body; read with {@code GET …/captions/{lang}} — served privately, only to people
 * who may watch the video, never through the public media proxy.
 */
@RestController
@RequestMapping("/api/v1/media/videos/{id}/captions")
@PreAuthorize("isAuthenticated()")
public class VideoCaptionController {

    private static final MediaType VTT = MediaType.parseMediaType("text/vtt;charset=UTF-8");

    private final VideoCaptionService captions;

    public VideoCaptionController(VideoCaptionService captions) { this.captions = captions; }

    @GetMapping
    public List<VideoCaptionService.CaptionView> list(@PathVariable UUID id) {
        return captions.list(SecurityUtils.requireCurrentUserId(), id);
    }

    @PutMapping(value = "/{lang}", consumes = {"text/vtt", "text/plain", MediaType.APPLICATION_OCTET_STREAM_VALUE})
    public VideoCaptionService.CaptionView put(@PathVariable UUID id, @PathVariable String lang, @RequestBody String body,
                                               @RequestParam(required = false) String label) {
        return captions.put(SecurityUtils.requireCurrentUserId(), id, lang, body, label);
    }

    @GetMapping(value = "/{lang}", produces = "text/vtt")
    public ResponseEntity<InputStreamResource> read(@PathVariable UUID id, @PathVariable String lang) {
        return ResponseEntity.ok()
                .contentType(VTT)
                .cacheControl(CacheControl.maxAge(Duration.ofMinutes(5)).cachePrivate())
                .header("X-Content-Type-Options", "nosniff")
                .header(HttpHeaders.CONTENT_DISPOSITION, "inline")
                .body(new InputStreamResource(captions.open(SecurityUtils.requireCurrentUserId(), id, lang)));
    }

    @DeleteMapping("/{lang}")
    public ResponseEntity<Void> delete(@PathVariable UUID id, @PathVariable String lang) {
        captions.delete(SecurityUtils.requireCurrentUserId(), id, lang);
        return ResponseEntity.noContent().build();
    }
}
