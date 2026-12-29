package ak.dev.nibras.app.media.video;

import ak.dev.nibras.app.security.SecurityUtils;
import org.springframework.core.io.InputStreamResource;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Duration;
import java.util.UUID;

/**
 * BF3: the caption-aware HLS documents (see {@link VideoHlsService}). Deliberately no {@code @PreAuthorize}: players
 * fetch these without an {@code Authorization} header, so access is decided per request by the service — public video,
 * owner, or a valid playback token — and every refusal is a 404 that does not reveal whether the video exists.
 */
@RestController
@RequestMapping("/api/v1/media/videos/{id}/hls")
public class VideoHlsController {

    private static final MediaType M3U8 = MediaType.parseMediaType("application/vnd.apple.mpegurl");
    private static final MediaType VTT = MediaType.parseMediaType("text/vtt;charset=UTF-8");

    private final VideoHlsService hls;

    public VideoHlsController(VideoHlsService hls) { this.hls = hls; }

    @GetMapping("/master.m3u8")
    public ResponseEntity<String> master(@PathVariable UUID id, @RequestParam(name = "t", required = false) String token) {
        VideoRow v = hls.requirePlayable(id, SecurityUtils.getCurrentUserId().orElse(null), token);
        return text(hls.master(v, token), M3U8);
    }

    @GetMapping("/subs/{lang}.m3u8")
    public ResponseEntity<String> subtitles(@PathVariable UUID id, @PathVariable String lang,
                                            @RequestParam(name = "t", required = false) String token) {
        VideoRow v = hls.requirePlayable(id, SecurityUtils.getCurrentUserId().orElse(null), token);
        return text(hls.subtitlePlaylist(v, lang, token), M3U8);
    }

    @GetMapping("/subs/{lang}.vtt")
    public ResponseEntity<InputStreamResource> vtt(@PathVariable UUID id, @PathVariable String lang,
                                                   @RequestParam(name = "t", required = false) String token) {
        VideoRow v = hls.requirePlayable(id, SecurityUtils.getCurrentUserId().orElse(null), token);
        return ResponseEntity.ok().contentType(VTT)
                .cacheControl(CacheControl.maxAge(Duration.ofMinutes(5)).cachePrivate())
                .header("X-Content-Type-Options", "nosniff")
                .body(new InputStreamResource(hls.vtt(v, lang)));
    }

    /** Short private cache: a new or deleted track must show up quickly; tokens make the URL per-viewer anyway. */
    private static ResponseEntity<String> text(String body, MediaType type) {
        return ResponseEntity.ok().contentType(type)
                .cacheControl(CacheControl.maxAge(Duration.ofSeconds(60)).cachePrivate())
                .header("X-Content-Type-Options", "nosniff")
                .body(body);
    }
}
