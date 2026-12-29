package ak.dev.nibras.app.feed.reels;

import ak.dev.nibras.app.common.cache.RateLimiter;
import ak.dev.nibras.app.feed.reels.ReelDtos.*;
import ak.dev.nibras.app.user.entity.User;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.time.Duration;
import java.util.List;
import java.util.UUID;

/**
 * The Reels API (spec §24). A Reels feed is inherently personal, so every call needs a signed-in viewer; anonymous
 * callers get 401. Rankings, story types and actor lists are never accepted from the client.
 */
@RestController
@RequestMapping("/api/v1/reels")
@RequiredArgsConstructor
public class ReelsController {

    private final ReelEngineService engine;
    private final ReelEventService events;
    private final RateLimiter rateLimiter;

    /** One batch (8–10 Reels) with prefetch hints. Pass back {@code sessionId} from the previous response. */
    @GetMapping("/feed")
    public ResponseEntity<BatchResponse> feed(@RequestParam(required = false) String cursor,
                                              @RequestParam(required = false) Integer batch,
                                              @RequestParam(required = false) String sessionId,
                                              @AuthenticationPrincipal User user) {
        if (user == null) return ResponseEntity.status(HttpStatus.UNAUTHORIZED).build();
        return ResponseEntity.ok(engine.feed(user.getId(), sessionId, batch, cursor));
    }

    /** "Friends' Reels": Reels created or shared by mutual friends and followed accounts, newest first. */
    @GetMapping("/friends")
    public ResponseEntity<FriendsResponse> friends(@RequestParam(required = false) String cursor,
                                                   @RequestParam(defaultValue = "20") int limit,
                                                   @AuthenticationPrincipal User user) {
        if (user == null) return ResponseEntity.status(HttpStatus.UNAUTHORIZED).build();
        return ResponseEntity.ok(engine.friends(user.getId(), cursor, limit));
    }

    /** The "Following" tab: Reels from accounts the viewer follows, newest first (cursor-paged, gated). */
    @GetMapping("/following")
    public ResponseEntity<FriendsResponse> following(@RequestParam(required = false) String cursor,
                                                     @RequestParam(defaultValue = "20") int limit,
                                                     @AuthenticationPrincipal User user) {
        if (user == null) return ResponseEntity.status(HttpStatus.UNAUTHORIZED).build();
        return ResponseEntity.ok(engine.following(user.getId(), cursor, limit));
    }

    /** The "Latest" tab: every public Reel newest first (global, cursor-paged, gated for blocks/mutes/privacy/hidden). */
    @GetMapping("/latest")
    public ResponseEntity<FriendsResponse> latest(@RequestParam(required = false) String cursor,
                                                  @RequestParam(defaultValue = "20") int limit,
                                                  @AuthenticationPrincipal User user) {
        if (user == null) return ResponseEntity.status(HttpStatus.UNAUTHORIZED).build();
        return ResponseEntity.ok(engine.latest(user.getId(), cursor, limit));
    }

    /** Batched view / interaction / feedback events for one Reel (≤ 50). Acknowledged at once, processed asynchronously. */
    @PostMapping("/{id}/events")
    public ResponseEntity<EventsAck> events(@PathVariable UUID id, @RequestBody EventsRequest body,
                                            @AuthenticationPrincipal User user) {
        if (user == null) return ResponseEntity.status(HttpStatus.UNAUTHORIZED).build();
        rateLimiter.check("reel-events", user.getId(), 60, Duration.ofMinutes(1));
        List<ReelEvent> list = body == null ? null : body.events();
        return ResponseEntity.accepted().body(events.accept(user.getId(), id, list));
    }

    /** The viewer closed the Reels tab: drop the session embedding and the cached batch. */
    @PostMapping("/session/end")
    public ResponseEntity<Void> endSession(@RequestParam String sessionId, @AuthenticationPrincipal User user) {
        if (user == null) return ResponseEntity.status(HttpStatus.UNAUTHORIZED).build();
        engine.endSession(user.getId(), sessionId);
        return ResponseEntity.noContent().build();
    }
}
