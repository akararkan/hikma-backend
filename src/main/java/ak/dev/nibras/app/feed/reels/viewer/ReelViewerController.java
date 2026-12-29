package ak.dev.nibras.app.feed.reels.viewer;

import ak.dev.nibras.app.common.cache.RateLimiter;
import ak.dev.nibras.app.feed.reels.ReelDtos.EventsAck;
import ak.dev.nibras.app.feed.reels.ReelDtos.ReelCard;
import ak.dev.nibras.app.feed.reels.ReelDtos.ReelEvent;
import ak.dev.nibras.app.feed.reels.ReelEventService;
import ak.dev.nibras.app.feed.reels.viewer.ReelViewerDtos.*;
import ak.dev.nibras.app.user.entity.User;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.time.Duration;
import java.util.*;

/**
 * The Reels viewer API (docs/feed/REELS_VIEWER.md). Additive beside {@code ReelsController}
 * ({@code /feed}, {@code /friends}, {@code /{id}/events}, {@code /session/end}), which stays as it was.
 */
@RestController
@RequestMapping("/api/v1/reels")
public class ReelViewerController {

    private static final int MAX_EVENTS = 100;

    private final ReelViewerService viewer;
    private final ReelEventService events;
    private final RateLimiter rateLimiter;
    private final ReelViewerProperties props;
    private final MeterRegistry meters;

    public ReelViewerController(ReelViewerService viewer, ReelEventService events, RateLimiter rateLimiter,
                                ReelViewerProperties props, MeterRegistry meters) {
        this.viewer = viewer; this.events = events; this.rateLimiter = rateLimiter; this.props = props; this.meters = meters;
    }

    @GetMapping("/{id}")
    public ReelCard get(@PathVariable UUID id, @AuthenticationPrincipal User user) {
        return viewer.get(me(user), id);
    }

    @GetMapping("/pinned")
    public List<ReelCard> pinned(@RequestParam UUID authorId, @AuthenticationPrincipal User user) {
        return viewer.pinned(me(user), authorId);
    }

    // ── like / save / repost (idempotent by construction) ─────────────────

    @PutMapping("/{id}/like")
    public LikeResult like(@PathVariable UUID id, @AuthenticationPrincipal User user) { return viewer.like(me(user), id, true); }

    @DeleteMapping("/{id}/like")
    public LikeResult unlike(@PathVariable UUID id, @AuthenticationPrincipal User user) { return viewer.like(me(user), id, false); }

    @PutMapping("/{id}/save")
    public SaveResult save(@PathVariable UUID id, @RequestBody(required = false) SaveRequest body, @AuthenticationPrincipal User user) {
        return viewer.save(me(user), id, true, body == null ? null : body.collection());
    }

    @DeleteMapping("/{id}/save")
    public SaveResult unsave(@PathVariable UUID id, @AuthenticationPrincipal User user) { return viewer.save(me(user), id, false, null); }

    @PutMapping("/{id}/repost")
    public RepostResult repost(@PathVariable UUID id, @AuthenticationPrincipal User user) { return viewer.repost(me(user), id, true); }

    @DeleteMapping("/{id}/repost")
    public RepostResult unrepost(@PathVariable UUID id, @AuthenticationPrincipal User user) { return viewer.repost(me(user), id, false); }

    // ── share / not interested / translate ──────────────────────────────

    @PostMapping("/{id}/share")
    public ShareResult share(@PathVariable UUID id, @RequestBody(required = false) ShareRequest body,
                             @RequestHeader(value = "Idempotency-Key", required = false) String key,
                             @AuthenticationPrincipal User user) {
        return viewer.share(me(user), id, body, key);
    }

    @PostMapping("/{id}/not-interested")
    public NotInterestedResult notInterested(@PathVariable UUID id, @RequestBody(required = false) NotInterestedRequest body,
                                             @AuthenticationPrincipal User user) {
        return viewer.notInterested(me(user), id, body);
    }

    /** Copy link: the public share page, the web-app link and the app deep link for this reel. Does NOT count a share. */
    @GetMapping("/{id}/link")
    public LinkResult link(@PathVariable UUID id, @AuthenticationPrincipal User user) {
        return viewer.linkInfo(me(user), id);
    }

    /** The Report sheet's reasons (i18n keys {@code report.reason.<code>}). Static path: matched before {@code /{id}}. */
    @GetMapping("/report-reasons")
    public List<ReportReasonDto> reportReasons(@AuthenticationPrincipal User user) {
        me(user);
        return viewer.reportReasons();
    }

    /** Report this reel: filed to the safety queue AND hidden for the reporter; {@code canBlock} offers "Block @creator". */
    @PostMapping("/{id}/report")
    public ReportResult report(@PathVariable UUID id, @RequestBody(required = false) ReportRequest body,
                               @AuthenticationPrincipal User user) {
        return viewer.report(me(user), id, body);
    }

    // POST /{id}/translate lives in ReelExtrasController (v2 extras): real providers, 501 while none is configured.

    // ── comments ─────────────────────────────────────────────────────────

    @GetMapping("/{id}/comments")
    public CommentsPage comments(@PathVariable UUID id, @RequestParam(defaultValue = "top") String sort,
                                 @RequestParam(required = false) String cursor, @RequestParam(defaultValue = "20") int limit,
                                 @AuthenticationPrincipal User user) {
        int offset = 0;
        if (cursor != null && cursor.startsWith("o")) {
            try { offset = Integer.parseInt(cursor.substring(1)); cursor = null; } catch (NumberFormatException ignored) { /* time cursor */ }
        }
        return viewer.listComments(me(user), id, sort, cursor, offset, limit);
    }

    @PostMapping("/{id}/comments")
    public Map<String, Object> comment(@PathVariable UUID id, @RequestBody CommentRequest body,
                                       @RequestHeader(value = "Idempotency-Key", required = false) String key,
                                       @AuthenticationPrincipal User user) {
        return viewer.addComment(me(user), id, body, key);
    }

    @PatchMapping("/{id}/comments/{commentId}")
    public ResponseEntity<Void> editComment(@PathVariable UUID id, @PathVariable UUID commentId, @RequestBody CommentEdit body,
                                            @AuthenticationPrincipal User user) {
        viewer.editComment(me(user), id, commentId, body);
        return ResponseEntity.noContent().build();
    }

    @DeleteMapping("/{id}/comments/{commentId}")
    public ResponseEntity<Void> deleteComment(@PathVariable UUID id, @PathVariable UUID commentId, @AuthenticationPrincipal User user) {
        viewer.deleteComment(me(user), id, commentId);
        return ResponseEntity.noContent().build();
    }

    @PutMapping("/{id}/comments/{commentId}/pin")
    public ResponseEntity<Void> pinComment(@PathVariable UUID id, @PathVariable UUID commentId, @AuthenticationPrincipal User user) {
        viewer.pinComment(me(user), id, commentId, true);
        return ResponseEntity.noContent().build();
    }

    @DeleteMapping("/{id}/comments/{commentId}/pin")
    public ResponseEntity<Void> unpinComment(@PathVariable UUID id, @PathVariable UUID commentId, @AuthenticationPrincipal User user) {
        viewer.pinComment(me(user), id, commentId, false);
        return ResponseEntity.noContent().build();
    }

    // ── creator tools ────────────────────────────────────────────────────

    @GetMapping("/{id}/insights")
    public Insights insights(@PathVariable UUID id, @AuthenticationPrincipal User user) { return viewer.insights(me(user), id); }

    @PatchMapping("/{id}")
    public ReelCard patch(@PathVariable UUID id, @RequestBody ReelPatch body,
                          @RequestHeader(value = "If-Match", required = false) String ifMatch, @AuthenticationPrincipal User user) {
        return viewer.patch(me(user), id, body, ak.dev.nibras.app.common.web.Versions.parseIfMatch(ifMatch));
    }

    @PutMapping("/{id}/pin")
    public ResponseEntity<Void> pin(@PathVariable UUID id, @AuthenticationPrincipal User user) {
        viewer.pin(me(user), id, true);
        return ResponseEntity.noContent().build();
    }

    @DeleteMapping("/{id}/pin")
    public ResponseEntity<Void> unpin(@PathVariable UUID id, @AuthenticationPrincipal User user) {
        viewer.pin(me(user), id, false);
        return ResponseEntity.noContent().build();
    }

    @PutMapping("/{id}/archive")
    public ResponseEntity<Void> archive(@PathVariable UUID id, @AuthenticationPrincipal User user) {
        viewer.archive(me(user), id, true);
        return ResponseEntity.noContent().build();
    }

    @DeleteMapping("/{id}/archive")
    public ResponseEntity<Void> unarchive(@PathVariable UUID id, @AuthenticationPrincipal User user) {
        viewer.archive(me(user), id, false);
        return ResponseEntity.noContent().build();
    }

    @DeleteMapping("/{id}")
    public ResponseEntity<Void> delete(@PathVariable UUID id, @AuthenticationPrincipal User user) {
        viewer.delete(me(user), id);
        return ResponseEntity.noContent().build();
    }

    // ── events (batched, any reel) ──────────────────────────────────────

    /**
     * The viewer's spec §9.3 events, many reels per batch. Learning events are mapped onto the engine's event model
     * (the same processing as {@code POST /{id}/events}); UI-only events are counted as anonymous metrics.
     */
    @PostMapping("/events")
    public ResponseEntity<EventsAck> events(@RequestBody(required = false) ViewerEvents body, @AuthenticationPrincipal User user) {
        UUID viewerId = me(user);
        rateLimiter.check("reel-events", viewerId, 60, Duration.ofMinutes(1));
        List<ViewerEvent> list = body == null || body.events() == null ? List.of() : body.events();
        int ignored = Math.max(0, list.size() - MAX_EVENTS);
        if (list.size() > MAX_EVENTS) list = list.subList(0, MAX_EVENTS);
        Map<UUID, List<ReelEvent>> byReel = new LinkedHashMap<>();
        int uiOnly = 0;
        for (ViewerEvent e : list) {
            String t = ReelViewerEvents.norm(e == null ? null : e.type());
            if (e == null || !ReelViewerEvents.TYPES.contains(t) || e.reelId() == null) { ignored++; continue; }
            meters.counter("feed.reels.viewer.event", "type", t).increment();
            if ("view_start".equals(t) && e.ttffMs() != null && e.ttffMs() >= 0 && e.ttffMs() < 120_000) {
                Timer.builder("feed.reels.viewer.ttff").publishPercentiles(0.5, 0.95).register(meters)
                        .record(Duration.ofMillis(e.ttffMs()));
            }
            ReelEvent mapped = ReelViewerEvents.toEngine(e);
            if (mapped == null) { uiOnly++; continue; }
            byReel.computeIfAbsent(e.reelId(), k -> new ArrayList<>()).add(mapped);
        }
        int accepted = uiOnly, dup = 0;
        for (Map.Entry<UUID, List<ReelEvent>> g : byReel.entrySet()) {
            EventsAck a = events.accept(viewerId, g.getKey(), g.getValue());
            accepted += a.accepted();
            ignored += a.ignored();
            dup += a.duplicates();
        }
        return ResponseEntity.accepted().body(new EventsAck(accepted, ignored, dup));
    }

    private static UUID me(User user) {
        if (user == null) throw new ReelViewerException(HttpStatus.UNAUTHORIZED, "AUTH_REQUIRED", "Sign in to continue.");
        return user.getId();
    }
}
