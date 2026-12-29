package ak.dev.nibras.app.post.cassandra.controller;

import ak.dev.nibras.app.common.messages.PostMessages;
import ak.dev.nibras.app.post.cassandra.entity.MentionByUserEntity;
import ak.dev.nibras.app.post.cassandra.entity.PostByHashtagEntity;
import ak.dev.nibras.app.post.cassandra.service.CassandraHashtagService;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@RestController
@RequestMapping("/api/v1")
@RequiredArgsConstructor
public class CassandraHashtagController {

    private final CassandraHashtagService hashtagService;
    /** Banned / hidden tags (new tag system) are not reachable through the legacy hashtag feed either. */
    private final ak.dev.nibras.app.search.tag.LegacyTagGate tagGate;

    /** "Only me" / "Followers" posts, held and deleted posts, private accounts (post/audience). Absent only in hand-wired unit tests. */
    private ak.dev.nibras.app.post.audience.VisiblePosts visiblePosts;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setVisiblePosts(ak.dev.nibras.app.post.audience.VisiblePosts visiblePosts) { this.visiblePosts = visiblePosts; }

    @GetMapping("/hashtags/{tag}/posts")
    public List<PostByHashtagEntity> postsForTag(@PathVariable String tag,
                                                 @RequestParam(defaultValue = "20") int pageSize,
                                                 @RequestParam(required = false) Instant cursor) {
        tagGate.requireViewable(tag);
        List<PostByHashtagEntity> rows = cursor == null
                ? hashtagService.postsForTag(tag, pageSize)
                : hashtagService.postsForTagAfter(tag, cursor, pageSize);
        return visiblePosts == null ? rows
                : visiblePosts.filter(ak.dev.nibras.app.security.SecurityUtils.getCurrentUserId().orElse(null), rows, PostByHashtagEntity::getPostId);
    }

    @GetMapping("/hashtags/{tag}/usage")
    public Map<String, Object> usage(@PathVariable String tag) {
        tagGate.requireViewable(tag);
        return Map.of("hashtag", tag.toLowerCase(),
                      "postCount", hashtagService.postCountFor(tag));
    }

    /**
     * Legacy raw mention feed — owner-scoped: your mention inbox is private,
     * so the path id must be the caller's own. Prefer the hydrated
     * {@code GET /api/v1/mentions/me}.
     */
    @GetMapping("/users/{userId}/mentions")
    public List<MentionByUserEntity> mentionsForUser(@PathVariable UUID userId,
                                                     @RequestParam(defaultValue = "20") int pageSize) {
        UUID me = ak.dev.nibras.app.security.SecurityUtils.getCurrentUserId().orElse(null);
        if (me == null || !me.equals(userId)) {
            throw new ak.dev.nibras.app.common.exception.ForbiddenException(
                    PostMessages.NOT_OWNER_MSG, PostMessages.NOT_OWNER);
        }
        List<MentionByUserEntity> rows = hashtagService.mentionsForUser(userId, pageSize);
        // A mention inside a post the caller may no longer see (its author narrowed it to "Only me" or "Followers")
        // does not keep showing its text here.
        return visiblePosts == null ? rows : visiblePosts.filter(me, rows, ak.dev.nibras.app.common.controller.MentionController::postOfMention);
    }
}
