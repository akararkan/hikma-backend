package ak.dev.nibras.app.create.probe;

import ak.dev.nibras.app.common.cache.RateLimiter;
import ak.dev.nibras.app.common.exception.AppException;
import ak.dev.nibras.app.common.exception.UnauthorizedException;
import ak.dev.nibras.app.create.CreateProperties;
import ak.dev.nibras.app.security.SecurityUtils;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.time.Duration;
import java.util.UUID;

/**
 * {@code POST /api/v1/media/probe} (docs/create/CREATE_FLOW.md section 4): send the FIRST bytes of a file (multipart
 * {@code file}) or a JSON declaration. Nothing is stored.
 */
@RestController
@RequestMapping("/api/v1/media")
public class MediaProbeController {

    private final MediaProbeService probe;
    private final CreateProperties props;
    private final RateLimiter rateLimiter;

    public MediaProbeController(MediaProbeService probe, CreateProperties props, RateLimiter rateLimiter) {
        this.probe = probe; this.props = props; this.rateLimiter = rateLimiter;
    }

    private UUID me() {
        UUID id = SecurityUtils.getCurrentUserId().orElseThrow(() -> new UnauthorizedException("Sign in to continue.", "AUTH_REQUIRED"));
        if (!props.isEnabled()) throw new AppException("The create flow is switched off.", HttpStatus.NOT_FOUND, "CREATE_DISABLED");
        rateLimiter.check("media-probe", id, props.getLimits().getCreatesPerMinute() * 3, Duration.ofMinutes(1));
        return id;
    }

    @PostMapping(value = "/probe", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @PreAuthorize("isAuthenticated()")
    public MediaProbeService.Result probeBytes(@RequestPart("file") MultipartFile file,
                                               @RequestParam(value = "totalBytes", required = false) Long totalBytes,
                                               @RequestParam(value = "surface", required = false) String surface) throws IOException {
        me();
        byte[] head = file.getInputStream().readNBytes(props.getProbe().getMaxBytes());
        return probe.probe(head, totalBytes != null ? totalBytes : file.getSize(), surface);
    }

    @PostMapping(value = "/probe", consumes = MediaType.APPLICATION_JSON_VALUE)
    @PreAuthorize("isAuthenticated()")
    public MediaProbeService.Result probeDeclared(@RequestBody MediaProbeService.Declared body) {
        me();
        return probe.probeDeclared(body);
    }
}
