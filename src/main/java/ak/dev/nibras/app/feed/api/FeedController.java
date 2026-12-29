package ak.dev.nibras.app.feed.api;

import ak.dev.nibras.app.common.exception.BadRequestException;
import ak.dev.nibras.app.common.exception.UnauthorizedException;
import ak.dev.nibras.app.common.messages.PostMessages;
import ak.dev.nibras.app.feed.FeedActions;
import ak.dev.nibras.app.feed.api.FeedDtos.*;
import ak.dev.nibras.app.feed.config.FeedProperties;
import ak.dev.nibras.app.feed.core.FeedReactionType;
import ak.dev.nibras.app.feed.ranking.FeedPipeline;
import ak.dev.nibras.app.feed.ranking.FeedPipeline.Request;
import ak.dev.nibras.app.feed.ranking.FeedPipeline.Surface;
import ak.dev.nibras.app.feed.ranking.FeedSessionService;
import ak.dev.nibras.app.common.cache.RateLimiter;
import ak.dev.nibras.app.common.exception.ResourceNotFoundException;
import ak.dev.nibras.app.feed.social.EligibilityService;
import ak.dev.nibras.app.post.cassandra.entity.FeedByUserEntity;
import ak.dev.nibras.app.post.cassandra.repository.PostByIdRepository;
import ak.dev.nibras.app.post.cassandra.service.CassandraCommentService;
import ak.dev.nibras.app.post.cassandra.service.CassandraSaveService;
import ak.dev.nibras.app.post.cassandra.service.CassandraViewService;
import ak.dev.nibras.app.post.cassandra.service.FeedTimelineService;
import ak.dev.nibras.app.post.cassandra.service.PostHydrator;
import ak.dev.nibras.app.post.dto.CommentResponse;
import ak.dev.nibras.app.user.entity.User;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * The personalized feed API (spec §24). Cursors are opaque; the server owns story types, scores and actor lists — nothing
 * of the kind is read from a request. Every endpoint is authenticated: a feed is personal by definition.
 */
@RestController
@RequestMapping("/api/v1")
public class FeedController {

    private final FeedPipeline pipeline;
    private final FeedActions actions;
    private final FeedProperties props;
    private final CassandraViewService views;
    private final FeedSessionService sessions;
    private final RateLimiter rateLimiter;
    private final FeedTimelineService timeline;
    private final EligibilityService eligibility;
    private final CassandraSaveService saves;
    private final CassandraCommentService commentService;
    private final PostHydrator hydrator;
    private final PostByIdRepository posts;

    /** "Only me" / "Followers" posts and private accounts (post/audience). Absent only in hand-wired unit tests. */
    private ak.dev.nibras.app.post.audience.VisiblePosts visiblePosts;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setVisiblePosts(ak.dev.nibras.app.post.audience.VisiblePosts visiblePosts) { this.visiblePosts = visiblePosts; }

    public FeedController(FeedPipeline pipeline, FeedActions actions, FeedProperties props, CassandraViewService views,
                          FeedSessionService sessions, RateLimiter rateLimiter, FeedTimelineService timeline,
                          EligibilityService eligibility, CassandraSaveService saves, CassandraCommentService commentService,
                          PostHydrator hydrator, PostByIdRepository posts) {
        this.pipeline = pipeline; this.actions = actions; this.props = props; this.views = views; this.sessions = sessions;
        this.rateLimiter = rateLimiter; this.timeline = timeline; this.eligibility = eligibility; this.saves = saves;
        this.commentService = commentService; this.hydrator = hydrator; this.posts = posts;
    }

    // ── feed surfaces ────────────────────────────────────────────────────────

    @GetMapping("/feed/for-you")
    public FeedPage forYou(@RequestParam(required = false) String cursor, @RequestParam(required = false) Integer limit,
                           @RequestParam(required = false) String sessionId, @AuthenticationPrincipal User user) {
        return run(user, Surface.FOR_YOU, cursor, limit, sessionId, false, null, null);
    }

    /** Chronological by default; {@code order=top} ranks the same window (§2). */
    @GetMapping("/feed/following")
    public FeedPage following(@RequestParam(required = false) String cursor, @RequestParam(required = false) Integer limit,
                              @RequestParam(defaultValue = "chronological") String order,
                              @RequestParam(required = false) String sessionId, @AuthenticationPrincipal User user) {
        return run(user, Surface.FOLLOWING, cursor, limit, sessionId, "top".equalsIgnoreCase(order), null, null);
    }

    @GetMapping("/feed/friends")
    public FeedPage friends(@RequestParam(required = false) String cursor, @RequestParam(required = false) Integer limit,
                            @RequestParam(required = false) String sessionId, @AuthenticationPrincipal User user) {
        return run(user, Surface.FRIENDS, cursor, limit, sessionId, false, null, null);
    }

    @GetMapping("/feed/trending")
    public FeedPage trending(@RequestParam(required = false) String cursor, @RequestParam(required = false) Integer limit,
                             @RequestParam(defaultValue = "global") String scope, @RequestParam(required = false) Integer scopeId,
                             @RequestParam(required = false) String sessionId,
                             @RequestParam(defaultValue = "false") boolean media,
                             @AuthenticationPrincipal User user) {
        if (!List.of("global", "region", "topic", "community").contains(scope.toLowerCase())) {
            throw new BadRequestException("scope must be global, region, topic or community.", "FEED_SCOPE_INVALID");
        }
        // media=true (Explore's grid): only posts with a picture or a video, widened with the newest photo posts
        // and reels. Absent = unchanged.
        UUID viewer = viewer(user);
        int n = limit == null ? props.getMix().getPageSize() : Math.max(1, Math.min(limit, 50));
        return pipeline.run(new Request(viewer, Surface.TRENDING, cursor, n, sessionId, false, scope.toLowerCase(), scopeId, media));
    }

    @GetMapping("/feed/research")
    public FeedPage research(@RequestParam(required = false) String cursor, @RequestParam(required = false) Integer limit,
                             @RequestParam(required = false) String sessionId, @AuthenticationPrincipal User user) {
        return run(user, Surface.RESEARCH, cursor, limit, sessionId, false, null, null);
    }

    @GetMapping("/feed/questions")
    public FeedPage questions(@RequestParam(required = false) String cursor, @RequestParam(required = false) Integer limit,
                              @RequestParam(required = false) String sessionId, @AuthenticationPrincipal User user) {
        return run(user, Surface.QUESTIONS, cursor, limit, sessionId, false, null, null);
    }

    private FeedPage run(User user, Surface surface, String cursor, Integer limit, String sessionId, boolean top,
                         String scope, Integer scopeId) {
        UUID viewer = viewer(user);
        int n = limit == null ? props.getMix().getPageSize() : Math.max(1, Math.min(limit, 50));
        return pipeline.run(new Request(viewer, surface, cursor, n, sessionId, top, scope, scopeId));
    }

    // ── signals the client sends ─────────────────────────────────────────────

    /** Batched, idempotent by event id; qualified-ness is computed server-side (§7). */
    @PostMapping("/feed/impressions")
    public ResponseEntity<Map<String, Integer>> impressions(@RequestBody ImpressionBatch batch, @AuthenticationPrincipal User user) {
        UUID viewer = viewer(user);
        rateLimiter.check("feed-impressions", viewer, 120, Duration.ofMinutes(1));
        return ResponseEntity.accepted().body(actions.recordImpressions(viewer, batch));
    }

    @PostMapping("/feed/feedback")
    public Map<String, Object> feedback(@RequestBody FeedbackRequest req, @AuthenticationPrincipal User user) {
        UUID viewer = viewer(user);
        rateLimiter.check("feed-feedback", viewer, 40, Duration.ofMinutes(1));
        return actions.feedback(viewer, req);
    }

    /** "Not Interested" with the follow-up reasons of §4.4: topic, author, seen too often, other. */
    @PostMapping("/feed/not-interested")
    public Map<String, Object> notInterested(@RequestBody FeedbackRequest req, @AuthenticationPrincipal User user) {
        String reason = req.reason() == null ? "" : req.reason().toUpperCase();
        String scope = req.scope() != null ? req.scope()
                : "NOT_INTERESTED_TOPIC".equals(reason) ? "TOPIC" : "NOT_INTERESTED_AUTHOR".equals(reason) ? "AUTHOR" : "POST";
        return actions.feedback(viewer(user), new FeedbackRequest(req.postId(), "NOT_INTERESTED", scope, req.reason(), req.surface(), req.contentType()));
    }

    @DeleteMapping("/feed/feedback/{id}")
    public ResponseEntity<Void> undoFeedback(@PathVariable UUID id, @AuthenticationPrincipal User user) {
        return actions.undoFeedback(viewer(user), id) ? ResponseEntity.noContent().build() : ResponseEntity.notFound().build();
    }

    @PostMapping("/feed/mute-friend-activity")
    public ResponseEntity<Void> muteFriendActivity(@RequestBody MuteActorRequest req, @AuthenticationPrincipal User user) {
        UUID actor;
        try { actor = UUID.fromString(req.actorId()); }
        catch (Exception e) { throw new BadRequestException("actorId is not valid.", "MUTE_INVALID"); }
        actions.muteFriendActivity(viewer(user), actor);
        return ResponseEntity.noContent().build();
    }

    @DeleteMapping("/feed/mute-friend-activity/{actorId}")
    public ResponseEntity<Void> unmuteFriendActivity(@PathVariable UUID actorId, @AuthenticationPrincipal User user) {
        actions.unmuteFriendActivity(viewer(user), actorId);
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/feed/mute-friend-activity")
    public List<ActorDto> mutedFriendActivity(@AuthenticationPrincipal User user) {
        return actions.mutedFriendActivity(viewer(user));
    }

    /** Social-context microcopy keys with English complete and the spec's drafts for ar / ckb / kmr (pending review). */
    @GetMapping("/feed/i18n")
    public Map<String, Object> i18n(@RequestParam(defaultValue = "en") String lang) { return FeedI18n.catalog(lang); }

    // ── activity-sharing privacy (§3.4) ──────────────────────────────────────

    @GetMapping("/me/privacy/activity-sharing")
    public ActivitySharingDto activitySharing(@AuthenticationPrincipal User user) { return actions.activitySharing(viewer(user)); }

    @PutMapping("/me/privacy/activity-sharing")
    public ActivitySharingDto updateActivitySharing(@RequestBody ActivitySharingDto body, @AuthenticationPrincipal User user) {
        return actions.updateActivitySharing(viewer(user), body);
    }

    // ── post-level helpers (§24) ─────────────────────────────────────────────

    /** Idempotent like: sending it twice records one like. */
    @PostMapping("/posts/{id}/like")
    public Map<String, Object> like(@PathVariable UUID id, @AuthenticationPrincipal User user) {
        UUID viewer = viewer(user);
        rateLimiter.checkReaction(viewer);
        return actions.like(viewer, id);
    }

    @DeleteMapping("/posts/{id}/like")
    public Map<String, Object> unlike(@PathVariable UUID id, @AuthenticationPrincipal User user) { return actions.unlike(viewer(user), id); }

    public record ReactBody(String type) { }

    @PostMapping("/posts/{id}/react")
    public Map<String, Object> react(@PathVariable UUID id, @RequestBody ReactBody body, @AuthenticationPrincipal User user) {
        FeedReactionType t = FeedReactionType.parse(body == null ? null : body.type());
        if (t == null) throw new BadRequestException("type must be one of LIKE, LOVE, INSIGHT, SUPPORT.", "REACTION_TYPE_INVALID");
        UUID viewer = viewer(user);
        rateLimiter.checkReaction(viewer);
        return actions.react(viewer, id, t);
    }

    @GetMapping("/posts/{id}/reactors")
    public ReactorsPage reactors(@PathVariable UUID id, @RequestParam(defaultValue = "30") int limit, @AuthenticationPrincipal User user) {
        return actions.reactors(viewer(user), id, limit);
    }

    /** Works for posts, research papers and questions; {@code type=POST|RESEARCH|QUESTION} is optional (detected from the id). */
    @GetMapping("/posts/{id}/why-seeing-this")
    public WhySeeingThis why(@PathVariable UUID id, @RequestParam(required = false) String type, @AuthenticationPrincipal User user) {
        return actions.why(viewer(user), id, type);
    }

    /** Same answer under a type-neutral path, for clients whose card is not a post (research paper, question). */
    @GetMapping("/feed/items/{id}/why-seeing-this")
    public WhySeeingThis whyItem(@PathVariable UUID id, @RequestParam(required = false) String type, @AuthenticationPrincipal User user) {
        return actions.why(viewer(user), id, type);
    }

    /** A view: idempotent per user, and it marks the post as seen so the feed does not repeat it. */
    @PostMapping("/posts/{id}/view")
    public Map<String, Object> view(@PathVariable UUID id, @AuthenticationPrincipal User user) {
        UUID viewer = viewer(user);
        // Only a post this viewer may not see is refused; ids that are not posts (papers, questions) count as before.
        if (visiblePosts != null && posts.findById(id).isPresent() && !visiblePosts.isVisible(viewer, id)) {
            throw new ResourceNotFoundException("Post not found.");
        }
        boolean counted = views.recordView(id, viewer);
        sessions.markSeen(viewer, id, Instant.now());
        return Map.of("postId", id, "counted", counted);
    }

    // ── "New posts" pill (§20.1) ──────────────────────────────────────────────

    /** How many followed posts are newer than {@code since} — drives the "New posts" pill without shifting the feed. */
    @GetMapping("/feed/new-count")
    public Map<String, Object> newCount(@RequestParam String since, @AuthenticationPrincipal User user) {
        UUID viewer = viewer(user);
        Instant t = ak.dev.nibras.app.feed.core.Cursors.decode("c", since);
        if (t == null) throw new BadRequestException("since must be an instant or a feed cursor.", "FEED_CURSOR_INVALID");
        var filter = eligibility.filterFor(viewer);
        long n = timeline.homeFeed(viewer, 50).stream()
                .filter(r -> r.getCreatedAt() != null && r.getCreatedAt().isAfter(t))
                .filter(r -> !viewer.equals(r.getAuthorId()) && !filter.hides(r.getAuthorId()))
                .count();
        return Map.of("count", n, "capped", n >= 50);
    }

    // ── idempotent save / comment aliases of the §24 endpoint list ───────────

    /** Idempotent: saving twice leaves it saved. (The older {@code POST /{id}/saves} toggles.) */
    @PostMapping("/posts/{id}/save")
    public Map<String, Object> save(@PathVariable UUID id, @RequestParam(required = false) String collection, @AuthenticationPrincipal User user) {
        UUID viewer = viewer(user);
        rateLimiter.checkSocial(viewer);
        requireLive(id, viewer);
        if (!saves.isSaved(id, viewer)) saves.toggleSave(id, viewer, collection);
        return Map.of("saved", true);
    }

    @DeleteMapping("/posts/{id}/save")
    public Map<String, Object> unsave(@PathVariable UUID id, @AuthenticationPrincipal User user) {
        UUID viewer = viewer(user);
        rateLimiter.checkSocial(viewer);
        if (saves.isSaved(id, viewer)) saves.toggleSave(id, viewer, null);
        return Map.of("saved", false);
    }

    public record CommentBody(String text, String mediaUrl, String mediaType) { }

    @PostMapping("/posts/{id}/comment")
    public CommentResponse comment(@PathVariable UUID id, @RequestBody CommentBody body, @AuthenticationPrincipal User user) {
        UUID viewer = viewer(user);
        rateLimiter.checkComment(viewer);
        requireLive(id, viewer);
        return hydrator.hydrate(commentService.createComment(id, viewer, body.text(), body.mediaUrl(), body.mediaType()));
    }

    private void requireLive(UUID postId, UUID viewer) {
        var p = posts.findById(postId).orElseThrow(() -> new ResourceNotFoundException("Post not found."));
        if (p.getStatus() != null && !"PUBLISHED".equalsIgnoreCase(p.getStatus())) throw new ResourceNotFoundException("Post not found.");
        // the author's audience and private accounts: the same 404, never a reason
        if (visiblePosts != null && !visiblePosts.isVisible(viewer, postId)) throw new ResourceNotFoundException("Post not found.");
    }

    private static UUID viewer(User user) {
        if (user == null) throw new UnauthorizedException(PostMessages.AUTH_REQUIRED_MSG);
        return user.getId();
    }
}
