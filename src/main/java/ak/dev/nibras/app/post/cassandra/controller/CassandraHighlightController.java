package ak.dev.nibras.app.post.cassandra.controller;

import ak.dev.nibras.app.common.exception.ForbiddenException;
import ak.dev.nibras.app.common.exception.UnauthorizedException;
import ak.dev.nibras.app.common.messages.PostMessages;
import ak.dev.nibras.app.post.dto.HighlightDtos;
import ak.dev.nibras.app.post.cassandra.service.CassandraHighlightService;
import ak.dev.nibras.app.user.entity.User;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

@RestController
@RequestMapping("/api/v1/highlights")
@RequiredArgsConstructor
public class CassandraHighlightController {

    private final CassandraHighlightService highlightService;

    /** {@code authorId} in the body is accepted for backward compatibility but IGNORED —
     *  the owner is always the authenticated caller. */
    public record CreateHighlightRequest(UUID authorId, String title, String coverUrl,
                                         int displayOrder) {}

    @PostMapping
    public HighlightDtos.Highlight create(@RequestBody CreateHighlightRequest req,
                                          @AuthenticationPrincipal User user) {
        if (user == null) throw new UnauthorizedException(PostMessages.AUTH_REQUIRED_MSG);
        return HighlightDtos.Highlight.of(highlightService.createHighlight(user.getId(), req.title(),
                                                req.coverUrl(), req.displayOrder()));
    }

    /** Reading someone's highlights is a story view: signed-in callers only (401 otherwise), and the author's account rules apply. */
    @GetMapping("/by-author/{authorId}")
    public List<HighlightDtos.Highlight> listFor(@PathVariable UUID authorId, @AuthenticationPrincipal User user) {
        if (user == null) throw new UnauthorizedException(PostMessages.AUTH_REQUIRED_MSG);
        return highlightService.listForViewer(authorId, user.getId());
    }

    @PostMapping("/{highlightId}/stories/{storyId}")
    public ResponseEntity<HighlightDtos.HighlightStory> addStory(@PathVariable UUID highlightId,
                                                           @PathVariable UUID storyId,
                                                           @AuthenticationPrincipal User user) {
        if (user == null) throw new UnauthorizedException(PostMessages.AUTH_REQUIRED_MSG);
        // Actor comes from the JWT — a client-supplied requesterId would defeat
        // the service's author check entirely.
        return highlightService.addStoryToHighlight(highlightId, storyId, user.getId())
                .map(HighlightDtos.HighlightStory::of)
                .map(ResponseEntity::ok)
                .orElseGet(() -> ResponseEntity.notFound().build());
    }

    @GetMapping("/{highlightId}/stories")
    public List<HighlightDtos.HighlightStory> storiesIn(@PathVariable UUID highlightId, @AuthenticationPrincipal User user) {
        if (user == null) throw new UnauthorizedException(PostMessages.AUTH_REQUIRED_MSG);
        return highlightService.storiesInForViewer(highlightId, user.getId());
    }

    @DeleteMapping("/{highlightId}/stories/{storyId}")
    public ResponseEntity<Void> removeStory(@PathVariable UUID highlightId,
                                            @PathVariable UUID storyId,
                                            @RequestParam Instant createdAt,
                                            @AuthenticationPrincipal User user) {
        if (user == null) throw new UnauthorizedException(PostMessages.AUTH_REQUIRED_MSG);
        highlightService.removeStoryFromHighlight(highlightId, createdAt, storyId, user.getId());
        return ResponseEntity.noContent().build();
    }

    /**
     * Re-order the authenticated user's highlights to match the supplied
     * sequence. Pass the full list of highlight ids in the desired
     * left-to-right order; foreign or unknown ids are silently skipped.
     * Re-running with the same list is a no-op.
     *
     * <p>Example body: {@code { "order": ["h1-uuid", "h2-uuid", ...] }}.</p>
     */
    public record ReorderRequest(List<UUID> order) {}

    @PatchMapping("/order")
    public List<HighlightDtos.Highlight> reorder(@RequestBody ReorderRequest req,
                                                 @AuthenticationPrincipal User user) {
        if (user == null) throw new UnauthorizedException(PostMessages.AUTH_REQUIRED_MSG);
        if (req == null || req.order() == null) {
            throw new ForbiddenException(PostMessages.ORDER_LIST_REQUIRED_MSG);
        }
        return highlightService.reorderHighlights(user.getId(), req.order()).stream().map(HighlightDtos.Highlight::of).toList();
    }
}
