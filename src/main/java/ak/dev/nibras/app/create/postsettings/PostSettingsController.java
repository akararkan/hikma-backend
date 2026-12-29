package ak.dev.nibras.app.create.postsettings;

import ak.dev.nibras.app.common.exception.AppException;
import ak.dev.nibras.app.common.exception.UnauthorizedException;
import ak.dev.nibras.app.feed.reels.viewer.ReelDownloadService;
import ak.dev.nibras.app.post.cassandra.entity.PostByIdEntity;
import ak.dev.nibras.app.post.cassandra.service.CassandraPostService;
import ak.dev.nibras.app.security.SecurityUtils;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.util.Locale;
import java.util.UUID;

/**
 * {@code GET/PATCH /api/v1/posts/{id}/settings}: the owner changes comments, like-count visibility and downloads of a
 * published post. Someone else's post answers a plain 404, like every other owner-only edit.
 */
@RestController
@RequestMapping("/api/v1/posts")
public class PostSettingsController {

    public record SettingsPatch(Boolean commentsOff, Boolean hideLikeCount, Boolean allowDownload) { }

    private final CassandraPostService posts;
    private final PostSettingsService settings;
    private final ObjectProvider<ReelDownloadService> downloads;
    private final ak.dev.nibras.app.post.actions.PostActionsService actions;

    public PostSettingsController(CassandraPostService posts, PostSettingsService settings, ObjectProvider<ReelDownloadService> downloads,
                                  ak.dev.nibras.app.post.actions.PostActionsService actions) {
        this.posts = posts; this.settings = settings; this.downloads = downloads; this.actions = actions;
    }

    // ── download (only when the creator allows it) ───────────────────────────

    /** Starts (or returns) the watermarked copy of this post's video: 202 while it is being made, 200 with a short-lived URL when ready. */
    @PostMapping("/{id}/download")
    @PreAuthorize("isAuthenticated()")
    public ResponseEntity<ReelDownloadService.Status> download(@PathVariable UUID id) {
        ReelDownloadService.Status s = downloadService().request(viewer(), id);
        return ResponseEntity.status("READY".equals(s.status()) ? HttpStatus.OK : HttpStatus.ACCEPTED).body(s);
    }

    @GetMapping("/{id}/download")
    @PreAuthorize("isAuthenticated()")
    public ReelDownloadService.Status downloadStatus(@PathVariable UUID id) {
        return downloadService().status(viewer(), id);
    }

    private ReelDownloadService downloadService() {
        ReelDownloadService d = downloads.getIfAvailable();
        if (d == null) throw new AppException("Downloads aren't available right now.", HttpStatus.SERVICE_UNAVAILABLE, "DOWNLOAD_UNAVAILABLE");
        return d;
    }

    private static UUID viewer() {
        return SecurityUtils.getCurrentUserId().orElseThrow(() -> new UnauthorizedException("Sign in to continue.", "AUTH_REQUIRED"));
    }

    @GetMapping("/{id}/settings")
    @PreAuthorize("isAuthenticated()")
    public PostSettingsService.Settings get(@PathVariable UUID id) {
        owned(id);
        return settings.get(id);
    }

    @PatchMapping("/{id}/settings")
    @PreAuthorize("isAuthenticated()")
    public PostSettingsService.Settings patch(@PathVariable UUID id, @RequestBody SettingsPatch body,
                                              @org.springframework.web.bind.annotation.RequestHeader(value = "If-Match", required = false) String ifMatch) {
        if (body == null) throw new ak.dev.nibras.app.common.exception.BadRequestException("Send the settings to change.", "SETTINGS_INVALID");
        // same guards as PATCH /posts/{id}: owner only, moderator lock, rate limit, If-Match, audit row and a new version
        return actions.editSettings(viewer(), id, body.commentsOff(), body.hideLikeCount(), body.allowDownload(), ifMatch);
    }

    private PostByIdEntity owned(UUID id) {
        UUID me = SecurityUtils.getCurrentUserId().orElseThrow(() -> new UnauthorizedException("Sign in to continue.", "AUTH_REQUIRED"));
        PostByIdEntity post = posts.getById(id);
        if (post == null || !me.equals(post.getAuthorId())
                || (post.getStatus() != null && "DELETED".equals(post.getStatus().toUpperCase(Locale.ROOT)))) {
            throw new AppException("Post not found.", HttpStatus.NOT_FOUND, "POST_NOT_FOUND");
        }
        return post;
    }
}
