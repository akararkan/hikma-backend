package ak.dev.nibras.app.post.story;

import ak.dev.nibras.app.common.exception.UnauthorizedException;
import ak.dev.nibras.app.common.messages.PostMessages;
import ak.dev.nibras.app.user.entity.User;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Story playback API (docs/stories/STORY_PLAYBACK.md). All additive; the older story endpoints are untouched. */
@RestController
@RequestMapping("/api/v1")
@RequiredArgsConstructor
public class StoryPlaybackController {

    private final StoryPlaybackService playback;
    private final StorySeenService seen;
    private final StoryEngagementService engagement;
    private final StorySocialService social;

    private static User need(User user) {
        if (user == null) throw new UnauthorizedException(PostMessages.AUTH_REQUIRED_MSG);
        return user;
    }

    // ── tray and playback ────────────────────────────────────────────────

    @GetMapping("/stories/tray")
    public StoryDtos.Tray tray(@AuthenticationPrincipal User user) {
        return playback.tray(need(user).getId());
    }

    /** One person's stories, oldest first, with where to start and what comes next. Watching is an account action: a token is required. */
    @GetMapping("/stories/users/{authorId}")
    public StoryDtos.Playback person(@PathVariable UUID authorId, @AuthenticationPrincipal User user) {
        return playback.playback(authorId, need(user).getId());
    }

    // ── seen ─────────────────────────────────────────────────────────────

    @PostMapping("/stories/seen")
    public StoryDtos.SeenResult markSeen(@RequestBody StoryDtos.SeenRequest req, @AuthenticationPrincipal User user) {
        return seen.markSeen(need(user).getId(), req == null ? null : req.storyIds());
    }

    @PostMapping("/stories/users/{authorId}/seen")
    public StoryDtos.SeenResult markAuthorSeen(@PathVariable UUID authorId, @AuthenticationPrincipal User user) {
        return seen.markAuthorSeen(need(user).getId(), authorId);
    }

    // ── reactions and replies ────────────────────────────────────────────

    @PutMapping("/stories/{storyId}/reaction")
    public StoryDtos.ReactionResult react(@PathVariable UUID storyId, @RequestBody StoryDtos.ReactionRequest req,
                                          @AuthenticationPrincipal User user) {
        return engagement.react(need(user).getId(), storyId, req == null ? null : req.reaction());
    }

    @DeleteMapping("/stories/{storyId}/reaction")
    public ResponseEntity<Void> unreact(@PathVariable UUID storyId, @AuthenticationPrincipal User user) {
        engagement.unreact(need(user).getId(), storyId);
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/stories/{storyId}/reply")
    public ResponseEntity<StoryDtos.ReplyResult> reply(@PathVariable UUID storyId, @RequestBody StoryDtos.ReplyRequest req,
                                                       @AuthenticationPrincipal User user) {
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(engagement.reply(need(user).getId(), storyId, req == null ? null : req.text(), req == null ? null : req.clientNonce()));
    }

    // ── owner ────────────────────────────────────────────────────────────

    @GetMapping("/stories/{storyId}/viewers")
    public StoryDtos.Viewers viewers(@PathVariable UUID storyId, @RequestParam(defaultValue = "30") int limit,
                                     @RequestParam(required = false) Long cursor, @RequestParam(required = false) String q,
                                     @AuthenticationPrincipal User user) {
        return engagement.viewers(need(user).getId(), storyId, limit, cursor, q);
    }

    @GetMapping("/stories/{storyId}/insights")
    public StoryDtos.Insights insights(@PathVariable UUID storyId, @AuthenticationPrincipal User user) {
        return engagement.insights(need(user).getId(), storyId);
    }

    @PatchMapping("/stories/{storyId}")
    public StoryDtos.Item patch(@PathVariable UUID storyId, @RequestBody StoryDtos.PatchRequest req, @AuthenticationPrincipal User user) {
        return engagement.patch(need(user).getId(), storyId, req);
    }

    // ── mute and hide-from ───────────────────────────────────────────────

    @GetMapping("/stories/muted")
    public Map<String, List<StoryDtos.Muted>> muted(@AuthenticationPrincipal User user) {
        return Map.of("items", social.mutedList(need(user).getId()));
    }

    @PutMapping("/stories/mute/{authorId}")
    public ResponseEntity<Void> mute(@PathVariable UUID authorId, @AuthenticationPrincipal User user) {
        social.mute(need(user).getId(), authorId);
        return ResponseEntity.noContent().build();
    }

    @DeleteMapping("/stories/mute/{authorId}")
    public ResponseEntity<Void> unmute(@PathVariable UUID authorId, @AuthenticationPrincipal User user) {
        social.unmute(need(user).getId(), authorId);
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/stories/hidden-from")
    public Map<String, List<StoryDtos.Person>> hiddenFrom(@AuthenticationPrincipal User user) {
        return Map.of("items", social.hiddenList(need(user).getId()));
    }

    @PutMapping("/stories/hidden-from/{userId}")
    public ResponseEntity<Void> hideFrom(@PathVariable UUID userId, @AuthenticationPrincipal User user) {
        social.hideFrom(need(user).getId(), userId);
        return ResponseEntity.noContent().build();
    }

    @DeleteMapping("/stories/hidden-from/{userId}")
    public ResponseEntity<Void> unhideFrom(@PathVariable UUID userId, @AuthenticationPrincipal User user) {
        social.unhideFrom(need(user).getId(), userId);
        return ResponseEntity.noContent().build();
    }
}
