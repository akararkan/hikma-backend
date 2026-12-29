package ak.dev.nibras.app.post.cassandra.controller;

import ak.dev.nibras.app.common.exception.UnauthorizedException;
import ak.dev.nibras.app.common.messages.PostMessages;
import ak.dev.nibras.app.post.cassandra.entity.MediaByPostEntity;
import ak.dev.nibras.app.post.cassandra.service.CassandraMediaService;
import ak.dev.nibras.app.user.entity.User;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.UUID;

/**
 * Post media CRUD. Reads are public; every mutation requires the caller to be
 * the post's author (verified against {@code posts_by_id}) — media mutations
 * do not pass through the post-service author guard, so the check lives here.
 */
@RestController
@RequestMapping("/api/v1/posts/{postId}/media")
@RequiredArgsConstructor
public class CassandraMediaController {

    private final CassandraMediaService mediaService;

    /** "Only me" / "Followers" posts, held and deleted posts, private accounts (post/audience). Absent only in hand-wired unit tests. */
    private ak.dev.nibras.app.post.audience.VisiblePosts visiblePosts;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setVisiblePosts(ak.dev.nibras.app.post.audience.VisiblePosts visiblePosts) { this.visiblePosts = visiblePosts; }

    public record AddMediaRequest(int sortOrder, String mediaType, String url,
                                  String thumbnailUrl, String s3Key,
                                  Integer durationSeconds, Long fileSizeBytes,
                                  String mimeType, String altText) {}

    @PostMapping
    public MediaByPostEntity addMedia(@PathVariable UUID postId,
                                      @RequestBody AddMediaRequest req,
                                      @AuthenticationPrincipal User user) {
        requireAuthenticatedAuthor(postId, user);
        // A post's photos and video never change after publishing (docs/post-actions/): this call used to accept ANY url, i.e. swap a file.
        throw mediaLocked();
    }

    @GetMapping
    public List<MediaByPostEntity> list(@PathVariable UUID postId) {
        if (visiblePosts != null && !visiblePosts.isVisible(ak.dev.nibras.app.security.SecurityUtils.getCurrentUserId().orElse(null), postId)) {
            throw new ak.dev.nibras.app.common.exception.ResourceNotFoundException("Post", "id", postId);
        }
        return mediaService.listFor(postId);
    }

    @DeleteMapping("/{mediaId}")
    public ResponseEntity<Void> remove(@PathVariable UUID postId,
                                       @PathVariable UUID mediaId,
                                       @RequestParam Integer sortOrder,
                                       @AuthenticationPrincipal User user) {
        requireAuthenticatedAuthor(postId, user);
        mediaService.requireEditable(postId, user.getId());
        mediaService.removeMedia(postId, sortOrder, mediaId);
        return ResponseEntity.noContent().build();
    }

    /** Replace the entire ordered media list (drag-and-drop reorder). */
    @PutMapping
    public List<MediaByPostEntity> replaceAll(@PathVariable UUID postId,
                                              @RequestBody List<MediaByPostEntity> newOrder,
                                              @AuthenticationPrincipal User user) {
        requireAuthenticatedAuthor(postId, user);
        // replace / reorder is the same file swap by another door: refused. Use PATCH /posts/{id} with removeMediaId to drop one photo.
        throw mediaLocked();
    }

    private static ak.dev.nibras.app.common.exception.BadRequestException mediaLocked() {
        return new ak.dev.nibras.app.common.exception.BadRequestException(
                "The photos and video of a post cannot be changed.", "FIELD_NOT_EDITABLE", java.util.Map.of("fields", java.util.List.of("media")));
    }

    private void requireAuthenticatedAuthor(UUID postId, User user) {
        if (user == null) throw new UnauthorizedException(PostMessages.AUTH_REQUIRED_MSG);
        mediaService.requireAuthor(postId, user.getId());
    }
}
