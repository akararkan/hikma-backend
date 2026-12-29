package ak.dev.nibras.app.create.layout;

import ak.dev.nibras.app.common.exception.UnauthorizedException;
import ak.dev.nibras.app.post.dto.PostResponse;
import ak.dev.nibras.app.security.SecurityUtils;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.util.UUID;

/** {@code PATCH /api/v1/posts/{id}/layout}: the owner changes how their published post is framed (no re-review). */
@RestController
@RequestMapping("/api/v1/posts")
public class PostLayoutController {

    private final ak.dev.nibras.app.post.actions.PostActionsService actions;

    public PostLayoutController(ak.dev.nibras.app.post.actions.PostActionsService actions) { this.actions = actions; }

    @PatchMapping("/{id}/layout")
    @PreAuthorize("isAuthenticated()")
    public PostResponse patch(@PathVariable UUID id, @RequestBody PostLayoutService.LayoutPatch body,
                              @org.springframework.web.bind.annotation.RequestHeader(value = "If-Match", required = false) String ifMatch) {
        UUID me = SecurityUtils.getCurrentUserId().orElseThrow(() -> new UnauthorizedException("Sign in to continue.", "AUTH_REQUIRED"));
        return actions.editLayout(me, id, body, ifMatch);
    }
}
