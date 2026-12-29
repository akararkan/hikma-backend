package ak.dev.nibras.app.post.actions;

import ak.dev.nibras.app.common.exception.UnauthorizedException;
import ak.dev.nibras.app.common.messages.PostMessages;
import ak.dev.nibras.app.post.dto.PostResponse;
import ak.dev.nibras.app.user.entity.User;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.util.UUID;

/**
 * "Recently deleted" (docs/post-actions/DESIGN.md): restore, list and delete-forever for the signed-in author's own posts. The owner
 * is always the session user (there is no user id in any path or body), and every call is checked again by
 * {@code ContentAccessPolicy} in the service; somebody else's post answers 403 and changes nothing, a guest 401.
 */
@RestController
@RequestMapping("/api/v1")
@io.swagger.v3.oas.annotations.tags.Tag(name = "posts")
@RequiredArgsConstructor
public class PostTrashController {

    private final PostActionsService actions;

    /**
     * Put a deleted post back, same date and place. Idempotent: restoring a post that is already live answers 200 with it. 404 once it
     * was purged (or deleted forever); 403 for somebody else's post or one moderators removed.
     */
    @PostMapping("/posts/{id}/restore")
    @PreAuthorize("isAuthenticated()")
    public ResponseEntity<PostResponse> restore(@PathVariable UUID id, @AuthenticationPrincipal User user) {
        if (user == null) throw new UnauthorizedException(PostMessages.AUTH_REQUIRED_MSG);
        PostResponse out = actions.restore(user.getId(), id);
        ResponseEntity.BodyBuilder ok = ResponseEntity.ok();
        if (out != null && out.version() != null) ok.eTag(ak.dev.nibras.app.common.web.Versions.etag(out.version()));
        return ok.body(out);
    }

    /** The author's own Recently deleted, newest deletion first: {@code {items:[{id,type,thumbnailUrl,deletedAt,purgeAfter}], nextCursor}}. No text. */
    @GetMapping("/me/posts/deleted")
    @PreAuthorize("isAuthenticated()")
    public PostActionsService.DeletedPage list(@RequestParam(required = false) String cursor,
                                               @RequestParam(defaultValue = "20") int limit,
                                               @AuthenticationPrincipal User user) {
        if (user == null) throw new UnauthorizedException(PostMessages.AUTH_REQUIRED_MSG);
        return actions.recentlyDeleted(user.getId(), cursor, limit);
    }

    /** Delete forever, now: rows, files and CDN keys go (a hidden copy stays for moderators while a report about it is open). 204, idempotent. */
    @DeleteMapping("/me/posts/deleted/{id}")
    @PreAuthorize("isAuthenticated()")
    public ResponseEntity<Void> deleteForever(@PathVariable UUID id, @AuthenticationPrincipal User user) {
        if (user == null) throw new UnauthorizedException(PostMessages.AUTH_REQUIRED_MSG);
        actions.deleteForever(user.getId(), id);
        return ResponseEntity.noContent().build();
    }
}
