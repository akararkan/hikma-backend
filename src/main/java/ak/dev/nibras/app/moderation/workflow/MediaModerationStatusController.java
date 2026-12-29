package ak.dev.nibras.app.moderation.workflow;

import ak.dev.nibras.app.common.exception.BadRequestException;
import ak.dev.nibras.app.common.exception.ForbiddenException;
import ak.dev.nibras.app.common.exception.ResourceNotFoundException;
import ak.dev.nibras.app.media.config.MediaProperties;
import ak.dev.nibras.app.media.dto.MediaDtos.UploadIntentRequest;
import ak.dev.nibras.app.media.dto.MediaDtos.UploadIntentResponse;
import ak.dev.nibras.app.media.entity.MediaRendition;
import ak.dev.nibras.app.media.enums.MediaKind;
import ak.dev.nibras.app.media.enums.MediaTier;
import ak.dev.nibras.app.media.repository.MediaRenditionRepository;
import ak.dev.nibras.app.media.service.MediaAssetService;
import ak.dev.nibras.app.research.service.S3StorageService;
import ak.dev.nibras.app.security.SecurityUtils;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Positive;
import lombok.RequiredArgsConstructor;
import org.springframework.core.io.InputStreamResource;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Comparator;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/**
 * What the OWNER of a file (or a moderator) can do about its moderation:
 *
 * <pre>
 *   POST /api/v1/media/uploads                 create an upload (validated; presigned, private target) — an alias of /assets/upload-intent
 *   GET  /api/v1/media/{id}/status             status, safe reason, appeal state — never a score
 *   POST /api/v1/media/{id}/appeal             contest a rejection
 *   GET  /api/v1/media/assets/{id}/preview     owner-only preview of a file that is still private
 * </pre>
 *
 * The {id} routes accept only a UUID in that segment, so they can never shadow an object key on the public media proxy
 * ({@code /api/v1/media/**}), whose keys start with a word ({@code media/}, {@code images/}, …). Every route is
 * authenticated: the public proxy is the one that must NOT answer for non-approved files.
 */
@RestController
@RequestMapping("/api/v1/media")
@RequiredArgsConstructor
@PreAuthorize("isAuthenticated()")
public class MediaModerationStatusController {

    private static final String UUID_SEG = "{id:[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}}";

    private final ModerationWorkflowService workflow;
    private final MediaAssetService mediaAssets;
    private final MediaProperties mediaProps;
    private final MediaRenditionRepository renditions;
    private final S3StorageService storage;
    private final WorkflowStore store;

    public record UploadRequest(@NotBlank String mime, @Positive long sizeBytes, String sha256, @NotBlank String type, String fileName) {}

    public record AppealRequest(@NotBlank String text) {}

    /** Step 01 (upload / quarantine): validate what can be validated before a single byte moves, then hand out a private target. */
    @PostMapping("/uploads")
    public ResponseEntity<UploadIntentResponse> createUpload(@Valid @RequestBody UploadRequest req,
                                                             @RequestHeader(value = "X-Media-Tier", required = false) String tier) {
        validateDeclared(req);
        return ResponseEntity.ok(mediaAssets.uploadIntent(SecurityUtils.requireCurrentUserId(),
                new UploadIntentRequest(req.mime(), req.sizeBytes(), req.sha256(), req.type()), MediaTier.parse(tier)));
    }

    @GetMapping({"/" + UUID_SEG + "/status", "/assets/" + UUID_SEG + "/status"})
    public Map<String, Object> status(@PathVariable UUID id, Authentication auth) {
        requireOwnerOrStaff(id, auth);
        return workflow.status(id).toMap();
    }

    @PostMapping({"/" + UUID_SEG + "/appeal", "/assets/" + UUID_SEG + "/appeal"})
    public Map<String, Object> appeal(@PathVariable UUID id, @Valid @RequestBody AppealRequest req) {
        return workflow.openAppeal(SecurityUtils.requireCurrentUserId(), id, req.text()).toMap();
    }

    /**
     * Preview of a file the public cannot see yet: its owner (to check what they uploaded) and moderators (to review).
     * Streams the best IMAGE rendition, or a video's poster; never cached; a moderator's view is recorded.
     */
    @GetMapping("/assets/" + UUID_SEG + "/preview")
    public ResponseEntity<InputStreamResource> preview(@PathVariable UUID id, Authentication auth) {
        boolean staff = staff(auth);
        requireOwnerOrStaff(id, auth);
        MediaRendition pick = renditions.findByIdMediaId(id).stream()
                .filter(r -> r.getObjectKey() != null && (r.getMime() != null && r.getMime().startsWith("image/") || "poster".equals(r.getId().getLabel())))
                .filter(r -> !r.getObjectKey().toLowerCase(Locale.ROOT).endsWith(".avif"))
                .max(Comparator.comparingLong(r -> r.getBytes() == null ? 0 : Math.min(r.getBytes(), 6_000_000L)))
                .orElseThrow(() -> new ResourceNotFoundException("Media preview", "id", id));
        S3StorageService.S3ObjectStream obj = storage.getObject(pick.getObjectKey());
        if (staff && !isOwner(id)) {
            store.action(id, "REVIEWER", auth.getName(), SecurityUtils.getCurrentUserId().orElse(null), "PREVIEW", null, null,
                    "moderator opened the preview", null, null, null, Map.of());
        }
        HttpHeaders h = new HttpHeaders();
        String ct = obj.contentType() == null || obj.contentType().isBlank() ? "application/octet-stream" : obj.contentType();
        h.setContentType(MediaType.parseMediaType(ct));
        h.set("X-Content-Type-Options", "nosniff");
        return ResponseEntity.ok().headers(h).cacheControl(CacheControl.noStore().cachePrivate()).body(new InputStreamResource(obj.inputStream()));
    }

    // ── helpers ──────────────────────────────────────────────────────────

    private void requireOwnerOrStaff(UUID id, Authentication auth) {
        if (staff(auth)) return;
        UUID owner = workflow.ownerOf(id).orElseThrow(() -> new ResourceNotFoundException("Media", "id", id));
        if (!owner.equals(SecurityUtils.requireCurrentUserId())) throw new ForbiddenException("This media does not belong to you.", "NOT_MEDIA_OWNER");
    }

    private boolean isOwner(UUID id) {
        return workflow.ownerOf(id).map(o -> o.equals(SecurityUtils.getCurrentUserId().orElse(null))).orElse(false);
    }

    private static boolean staff(Authentication auth) {
        return auth != null && auth.getAuthorities().stream().anyMatch(a -> a.getAuthority().equals("ROLE_ADMIN"));
    }

    /** Declared mime / extension / type must agree and the extension must not be blocked — the same rules the multipart path applies. */
    void validateDeclared(UploadRequest req) {
        MediaProperties.Security sec = mediaProps.getSecurity();
        String ext = null;
        if (req.fileName() != null) {
            int dot = req.fileName().lastIndexOf('.');
            if (dot >= 0 && dot < req.fileName().length() - 1) ext = req.fileName().substring(dot + 1).toLowerCase(Locale.ROOT);
        }
        if (ext != null && !sec.isAllowExecutables() && sec.getBlockedExtensions().contains(ext))
            throw new BadRequestException("Files of type ." + ext + " are not allowed.", "MEDIA_TYPE_BLOCKED");
        MediaKind byMime = MediaKind.classify(req.mime(), null);
        MediaKind byExt = ext == null ? null : MediaKind.classify(null, "x." + ext);
        if (byExt != null && byMime != MediaKind.FILE && byExt != byMime)
            throw new BadRequestException("The file extension does not match its declared type.", "MEDIA_CONTENT_MISMATCH");
        String type = req.type().toUpperCase(Locale.ROOT);
        boolean wantsImage = type.equals("IMAGE"), wantsVideo = type.equals("VIDEO") || type.equals("FILM") || type.equals("VIDEO_CLIP");
        if ((wantsImage && byMime != MediaKind.IMAGE) || (wantsVideo && byMime != MediaKind.VIDEO))
            throw new BadRequestException("The declared mime type does not match the media type.", "MEDIA_CONTENT_MISMATCH");
    }
}
