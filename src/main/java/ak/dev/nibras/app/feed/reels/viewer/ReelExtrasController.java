package ak.dev.nibras.app.feed.reels.viewer;

import ak.dev.nibras.app.user.entity.User;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.util.Map;
import java.util.UUID;

/** Reels viewer v2 extras (docs/feed/REELS_VIEWER.md "v2 extras"): creator defaults, download, remix, translation. */
@RestController
public class ReelExtrasController {

    private final ReelViewerService viewer;
    private final ReelDownloadService downloads;
    private final ReelRemixService remixes;
    private final ReelTranslationService translations;
    private final ReelSoundBackfill soundBackfill;
    private final ReelSharePageController sharePage;

    public ReelExtrasController(ReelViewerService viewer, ReelDownloadService downloads, ReelRemixService remixes,
                                ReelTranslationService translations, ReelSoundBackfill soundBackfill,
                                ReelSharePageController sharePage) {
        this.viewer = viewer; this.downloads = downloads; this.remixes = remixes; this.translations = translations;
        this.soundBackfill = soundBackfill; this.sharePage = sharePage;
    }

    public record CreatorSettingsBody(Boolean allowDownload, Boolean allowRemix) { }

    /** A creator's defaults for reels created from now on (both OFF until switched on). */
    @GetMapping("/api/v1/reels/settings")
    public ReelMetaStore.CreatorSettings settings(@AuthenticationPrincipal User user) {
        return viewer.creatorSettings(me(user));
    }

    @PutMapping("/api/v1/reels/settings")
    public ReelMetaStore.CreatorSettings saveSettings(@RequestBody CreatorSettingsBody body, @AuthenticationPrincipal User user) {
        return viewer.saveCreatorSettings(me(user), body == null ? null : body.allowDownload(), body == null ? null : body.allowRemix());
    }

    // ── download ─────────────────────────────────────────────────────────

    @PostMapping("/api/v1/reels/{id}/download")
    public ResponseEntity<ReelDownloadService.Status> download(@PathVariable UUID id, @AuthenticationPrincipal User user) {
        ReelDownloadService.Status s = downloads.request(me(user), id);
        return ResponseEntity.status("READY".equals(s.status()) ? HttpStatus.OK : HttpStatus.ACCEPTED).body(s);
    }

    @GetMapping("/api/v1/reels/{id}/download")
    public ReelDownloadService.Status downloadStatus(@PathVariable UUID id, @AuthenticationPrincipal User user) {
        return downloads.status(me(user), id);
    }

    // ── remix ────────────────────────────────────────────────────────────

    @PostMapping("/api/v1/reels/{id}/remix")
    public ResponseEntity<ReelRemixService.Status> remix(@PathVariable UUID id, @RequestBody ReelRemixService.RemixRequest body,
                                                         @AuthenticationPrincipal User user) {
        return ResponseEntity.accepted().body(remixes.request(me(user), id, body));
    }

    @GetMapping("/api/v1/reels/remixes/{remixId}")
    public ReelRemixService.Status remixStatus(@PathVariable UUID remixId, @AuthenticationPrincipal User user) {
        return remixes.status(me(user), remixId);
    }

    // ── translation ──────────────────────────────────────────────────────

    /** 501 {@code TRANSLATION_UNAVAILABLE} until the owner configures a provider ({@code nibras.translation.provider}). */
    @PostMapping("/api/v1/reels/{id}/translate")
    public ReelTranslationService.Result translate(@PathVariable UUID id, @RequestParam(required = false) String to,
                                                   @AuthenticationPrincipal User user) {
        return translations.translate(me(user), id, to);
    }

    // ── QR (spec §7.2 P3) ────────────────────────────────────────────────

    /** The public share link as a QR code — only for reels with a public preview (same rule as the share page). */
    @GetMapping(value = "/api/v1/reels/{id}/qr.svg", produces = "image/svg+xml")
    public ResponseEntity<String> qrSvg(@PathVariable UUID id) {
        if (sharePage.publicPreview(id) == null) throw ReelViewerException.unavailable();
        return ResponseEntity.ok().header("Cache-Control", "public, max-age=3600").header("X-Content-Type-Options", "nosniff")
                .body(QrCode.encode(viewer.link(id)).toSvg(8));
    }

    @GetMapping(value = "/api/v1/reels/{id}/qr.png", produces = "image/png")
    public ResponseEntity<byte[]> qrPng(@PathVariable UUID id) throws java.io.IOException {
        if (sharePage.publicPreview(id) == null) throw ReelViewerException.unavailable();
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        javax.imageio.ImageIO.write(QrCode.encode(viewer.link(id)).toImage(8), "png", out);
        return ResponseEntity.ok().header("Cache-Control", "public, max-age=3600").body(out.toByteArray());
    }

    // ── admin ────────────────────────────────────────────────────────────

    @PostMapping("/api/v1/admin/reels/sounds/backfill")
    @PreAuthorize("hasRole('ADMIN')")
    public Map<String, Object> backfillSounds(@RequestParam(defaultValue = "2000") int maxSounds,
                                              @RequestParam(defaultValue = "1000") int perSound) {
        ReelSoundBackfill.Report r = soundBackfill.run(maxSounds, perSound);
        return Map.of("soundsScanned", r.soundsScanned(), "postsScanned", r.postsScanned(),
                "reelsLinked", r.reelsLinked(), "alreadyLinked", r.alreadyLinked());
    }

    private static UUID me(User user) {
        if (user == null) throw new ReelViewerException(HttpStatus.UNAUTHORIZED, "AUTH_REQUIRED", "Sign in to continue.");
        return user.getId();
    }
}
