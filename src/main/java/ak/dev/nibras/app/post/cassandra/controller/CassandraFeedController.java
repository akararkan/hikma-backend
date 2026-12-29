package ak.dev.nibras.app.post.cassandra.controller;

import ak.dev.nibras.app.post.cassandra.entity.CommentByPostEntity;
import ak.dev.nibras.app.post.cassandra.entity.FeedByUserEntity;
import ak.dev.nibras.app.post.cassandra.entity.FriendSuggestionEntity;
import ak.dev.nibras.app.post.cassandra.entity.PostByAuthorEntity;
import ak.dev.nibras.app.post.cassandra.entity.PostByIdEntity;
import ak.dev.nibras.app.post.cassandra.entity.ReactionByUserEntity;
import ak.dev.nibras.app.post.cassandra.entity.ReelsByDayEntity;
import ak.dev.nibras.app.post.cassandra.entity.ReplyByCommentEntity;
import ak.dev.nibras.app.post.cassandra.entity.SaveByUserEntity;
import ak.dev.nibras.app.post.cassandra.entity.ShareByPostEntity;
import ak.dev.nibras.app.common.cache.RateLimiter;
import ak.dev.nibras.app.common.exception.UnauthorizedException;
import ak.dev.nibras.app.common.messages.PostMessages;
import ak.dev.nibras.app.common.util.Pages;
import ak.dev.nibras.app.post.cassandra.service.CassandraCommentService;
import ak.dev.nibras.app.post.cassandra.service.CassandraPostService;
import ak.dev.nibras.app.post.cassandra.service.CassandraReactionService;
import ak.dev.nibras.app.post.cassandra.service.CassandraSaveService;
import ak.dev.nibras.app.post.cassandra.service.CassandraShareService;
import ak.dev.nibras.app.post.cassandra.service.CassandraViewService;
import ak.dev.nibras.app.post.cassandra.service.FeedTimelineService;
import ak.dev.nibras.app.post.cassandra.service.FriendSuggestionService;
import ak.dev.nibras.app.post.cassandra.service.HomeFeedService;
import ak.dev.nibras.app.post.cassandra.service.ReelFeedService;
import ak.dev.nibras.app.post.cassandra.service.PostHydrator;
import ak.dev.nibras.app.activity.service.ReelViewService;
import ak.dev.nibras.app.post.dto.FeedItemResponse;
import ak.dev.nibras.app.post.dto.NewFollowingReelsResponse;
import ak.dev.nibras.app.post.dto.PostResponse;
import ak.dev.nibras.app.post.realtime.PostRealtimeService;
import ak.dev.nibras.app.user.entity.User;
import java.time.temporal.ChronoUnit;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import ak.dev.nibras.app.security.jwt.JwtTokenProvider;
import jakarta.servlet.http.HttpServletResponse;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import ak.dev.nibras.app.common.exception.ForbiddenException;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.util.StringUtils;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.multipart.MultipartHttpServletRequest;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import java.util.ArrayList;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Endpoints backed by Cassandra + Elasticsearch.
 *
 * Namespaced under /api/v1/posts to keep the legacy /api/v1/posts relational paths
 * working during the migration. Once the relational paths are removed this can be
 * renamed.
 */
@Slf4j
@RestController
@RequestMapping("/api/v1/posts")
@io.swagger.v3.oas.annotations.tags.Tag(name = "posts")
@RequiredArgsConstructor
public class CassandraFeedController {

    /** {@code /reels/following/new-count}: freshness window, fan-in scan and watch-slice sizes. */

    private static final int NEW_REEL_DAYS = 7;

    private static final int NEW_REEL_SCAN = 100;

    private static final int WATCH_SCAN    = 500;


    private final CassandraPostService     postService;
    private final FeedTimelineService      feedService;
    private final ak.dev.nibras.app.post.cassandra.service.HomeFeedService homeFeedService;
    private final ReelFeedService          reelFeedService;
    private final ReelViewService reelViewService;
    private final FriendSuggestionService  suggestionService;
    private final CassandraReactionService reactionService;
    private final CassandraViewService     viewService;
    private final CassandraCommentService  commentService;
    private final ak.dev.nibras.app.feed.ranking.CommentOrdering commentOrdering;
    private final ak.dev.nibras.app.post.comments.CommentPager commentPager;
    private final ak.dev.nibras.app.post.cassandra.repository.PostByIdRepository postRepo;
    private final CassandraSaveService     saveService;
    private final CassandraShareService    shareService;
    private final PostHydrator             hydrator;
    private final PostRealtimeService      postRealtimeService;
    private final ak.dev.nibras.app.media.service.MediaIngestService mediaIngest;
    private final JwtTokenProvider         jwtTokenProvider;
    private final ak.dev.nibras.app.admin.analytics.AnalyticsEventService analyticsEvents;
    /** Per-user write throttling; fail-open if Redis is down. */
    private final RateLimiter              rateLimiter;
    /** Edit / delete own posts (docs/post-actions/): the strict PATCH, the idempotent soft delete. */
    private final ak.dev.nibras.app.post.actions.PostActionsService postActions;

    /** Private accounts (docs/privacy/PRIVATE_ACCOUNTS.md): a non-follower gets 404 for a private account's post. */
    private ak.dev.nibras.app.user.privacy.PrivateAccounts privateAccounts = ak.dev.nibras.app.user.privacy.PrivateAccounts.NONE;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setPrivateAccounts(ak.dev.nibras.app.user.privacy.PrivateAccounts privateAccounts) {
        if (privateAccounts != null) this.privateAccounts = privateAccounts;
    }

    private ak.dev.nibras.app.user.privacy.PrivateAccountProperties privacyProps;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setPrivacyProps(ak.dev.nibras.app.user.privacy.PrivateAccountProperties privacyProps) {
        this.privacyProps = privacyProps;
    }

    /** The audience the author picked ("Only me", "Followers", public). Fail-closed default for hand-wired tests. */
    private ak.dev.nibras.app.post.audience.PostAudience postAudience = ak.dev.nibras.app.post.audience.PostAudience.WITHOUT_FOLLOWS;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setPostAudience(ak.dev.nibras.app.post.audience.PostAudience postAudience) {
        if (postAudience != null) this.postAudience = postAudience;
    }

    /** Is {@code viewer} in this post's audience? (Private accounts are checked separately, by privateAccounts.) */
    private boolean inAudience(UUID viewer, PostByIdEntity post) {
        var a = postAudience != null ? postAudience : ak.dev.nibras.app.post.audience.PostAudience.WITHOUT_FOLLOWS;
        return post == null || a.canSee(viewer, post.getAuthorId(), post.getVisibility());
    }

    private static UUID currentViewer() {
        return ak.dev.nibras.app.security.SecurityUtils.getCurrentUserId().orElse(null);
    }

    /**
     * 404 when the post belongs to a private account the viewer may not see, or is DELETED (its comments, replies, shares and links stay in
     * the database for the 30 days of "Recently deleted" but must read as missing), or is held / removed by moderators (only its author
     * and admins read those). A missing post passes (callers 404 it).
     */
    private void requirePrivacyVisible(UUID postId) {
        PostByIdEntity post = postService.getById(postId);
        UUID viewer = currentViewer();
        if (post != null && (!readableStatus(post, viewer)
                || !privateAccounts.canSee(viewer, post.getAuthorId()) || !inAudience(viewer, post))) {
            throw new ak.dev.nibras.app.common.exception.ResourceNotFoundException("Post", "id", postId);
        }
    }

    /** DELETED reads as missing for everybody; another non-published status is for the author and admins only (as the point read). */
    private static boolean readableStatus(PostByIdEntity post, UUID viewer) {
        String status = post.getStatus();
        if (status == null || "PUBLISHED".equalsIgnoreCase(status)) return true;
        if (CassandraPostService.DELETED.equals(status)) return false;
        if (viewer != null && viewer.equals(post.getAuthorId())) return true;
        var u = ak.dev.nibras.app.security.SecurityUtils.getCurrentUser().orElse(null);
        return u != null && u.getRole() == ak.dev.nibras.app.user.enums.Role.ADMIN;
    }
    private final ak.dev.nibras.app.post.cassandra.service.PostMediaResolver mediaResolver;

    @io.swagger.v3.oas.annotations.Operation(summary = "Create a post: {topicId, body, mediaIds} (files uploaded first through /api/v1/media)")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "201", description = "Created",
            content = @io.swagger.v3.oas.annotations.media.Content(
                    schema = @io.swagger.v3.oas.annotations.media.Schema(implementation = PostResponse.class)))
    @PostMapping(consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<PostResponse> create(@RequestBody CassandraPostService.CreatePostCommand cmd,
                                               @AuthenticationPrincipal User user) {
        if (user == null) throw new UnauthorizedException(PostMessages.AUTH_REQUIRED_MSG);
        rateLimiter.checkSocial(user.getId());
        // authorId is server-derived from the JWT — body-supplied authorId is ignored.
        // v1 contract: {"topicId", "body", "mediaIds"} — files uploaded beforehand
        // through the media pipeline are attached by id; their URLs are looked up
        // here, never taken from the client. A post without postType is TEXT, or
        // EMBEDDED when it carries files.
        List<String> mediaUrls = cmd.mediaUrls();
        List<String> mediaTypes = cmd.mediaTypes();
        List<String> mediaIds = cmd.mediaIds();
        String thumbnailUrl = cmd.thumbnailUrl();
        boolean byId = cmd.mediaIds() != null && cmd.mediaIds().stream().anyMatch(x -> x != null && !x.isBlank())
                && (cmd.mediaUrls() == null || cmd.mediaUrls().isEmpty());
        if (byId) {
            var resolved = mediaResolver.resolve(user.getId(), cmd.mediaIds());
            mediaUrls = resolved.urls();
            mediaTypes = resolved.types();
            mediaIds = resolved.ids();
            if (thumbnailUrl == null) thumbnailUrl = resolved.thumbnailUrl();
        }
        String postType = cmd.postType() != null && !cmd.postType().isBlank() ? cmd.postType()
                : (mediaUrls != null && !mediaUrls.isEmpty() ? "EMBEDDED" : "TEXT");
        CassandraPostService.CreatePostCommand authed = new CassandraPostService.CreatePostCommand(
                user.getId(),
                postType,
                cmd.visibility() != null ? cmd.visibility() : "PUBLIC",
                cmd.textContent(),
                cmd.audioTrackUrl(),
                cmd.audioTrackName(),
                cmd.locationName(),
                cmd.locationLat(),
                cmd.locationLng(),
                cmd.sharedPostId(),
                cmd.shareLink(),
                mediaUrls,
                mediaTypes,
                mediaIds,
                thumbnailUrl,
                cmd.soundId(),
                cmd.topicId());
        PostResponse created = hydrator.hydrate(postService.createPost(authed));
        return ResponseEntity.created(java.net.URI.create("/api/v1/posts/" + created.id())).body(created);
    }

    /**
     * Multipart create — used by the frontend when uploading photos / videos
     * directly with the post (reels, image posts). All form fields are
     * optional except {@code postType}. Files are streamed to R2 and the
     * resulting public URLs are written into the post.
     */
    /**
     * Multipart create — used by the frontend when uploading photos / videos
     * directly with the post (reels, image posts).
     *
     * <p>Robust by design:
     * <ul>
     *   <li>Form fields are read directly from {@code MultipartHttpServletRequest}
     *       so they bind reliably regardless of how Spring resolved
     *       {@code @RequestParam} for this multipart endpoint.</li>
     *   <li>Files are collected from <strong>every</strong> part name
     *       (`files`, `files[]`, `media`, `media[]`, `file`, `video`, `videos`,
     *       `image`, `images` — all work).</li>
     *   <li>If the post create fails after R2 uploads have happened, each
     *       successfully-uploaded S3 object is deleted to avoid orphan files
     *       on the bucket. The frontend gets a structured 500 with the cause.</li>
     * </ul>
     */
    @io.swagger.v3.oas.annotations.Operation(summary = "Create a post and upload its files in one multipart request")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "201", description = "Created",
            content = @io.swagger.v3.oas.annotations.media.Content(
                    schema = @io.swagger.v3.oas.annotations.media.Schema(implementation = PostResponse.class)))
    @PostMapping(consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<?> createMultipart(MultipartHttpServletRequest request,
                                             @AuthenticationPrincipal User user) {

        if (user == null) throw new UnauthorizedException(PostMessages.AUTH_REQUIRED_MSG);
        // Throttle BEFORE the R2 upload — a banned user shouldn't waste
        // bandwidth + storage round-trips just to be rejected at the end.
        rateLimiter.checkSocial(user.getId());

        // 1) Read form fields straight from the request — robust against
        //    @RequestParam quirks with mixed multipart binding.
        String postType      = paramOr(request, "postType",   "POST");
        String visibility    = paramOr(request, "visibility", "PUBLIC");
        String textContent   = paramOr(request, "textContent", null);
        String audioTrackUrl = paramOr(request, "audioTrackUrl", null);
        String audioTrackName= paramOr(request, "audioTrackName", null);
        String locationName  = paramOr(request, "locationName", null);
        Double locationLat   = parseDouble(paramOr(request, "locationLat", null));
        Double locationLng   = parseDouble(paramOr(request, "locationLng", null));
        UUID   sharedPostId  = parseUuid(paramOr(request, "sharedPostId", null));
        String shareLink     = paramOr(request, "shareLink", null);
        UUID   soundId       = parseUuid(paramOr(request, "soundId", null));
        Integer topicId      = parseInt(paramOr(request, "topicId", null));

        // 2) Route every file through the ingest pipeline (validation, quota,
        //    resize/EXIF-strip, video original+poster+async ladder). Validation
        //    problems (type/size/count/duration) surface as structured 400s via
        //    the global handler; ingestAll rolls its own uploads back on failure.
        List<MultipartFile> files = new ArrayList<>();
        for (List<MultipartFile> bucket : request.getMultiFileMap().values()) {
            for (MultipartFile f : bucket) {
                if (f != null && !f.isEmpty()) files.add(f);
            }
        }
        List<ak.dev.nibras.app.media.dto.IngestResult> ingested;
        try {
            ingested = mediaIngest.ingestAll(files,
                    ak.dev.nibras.app.media.enums.MediaSurface.POST_MEDIA, user.getId(), "posts/media");
        } catch (ak.dev.nibras.app.common.exception.AppException e) {
            throw e;   // structured 400/429/503 envelope — not a 502
        } catch (Exception e) {
            return ResponseEntity.status(HttpStatus.BAD_GATEWAY)
                    .body(Map.of("error", PostMessages.UPLOAD_FAILED, "message", String.valueOf(e.getMessage())));
        }

        List<String> mediaUrls  = new ArrayList<>();
        List<String> mediaTypes = new ArrayList<>();
        List<String> mediaIds   = new ArrayList<>();
        String thumbnailUrl     = null;
        for (var r : ingested) {
            mediaUrls.add(r.url());
            mediaTypes.add(legacyMediaType(r.kind()));
            mediaIds.add(r.assetId() == null ? "" : r.assetId().toString());
            if (thumbnailUrl == null && r.kind() == ak.dev.nibras.app.media.enums.MediaKind.VIDEO) {
                thumbnailUrl = r.thumbnailUrl();   // server-extracted poster
            }
        }

        // 2b) VOICE_POST: an uploaded audio file must surface in `audioTrackUrl`
        //     (not buried in mediaUrls) so the response is consistent with the
        //     JSON create path and the feed item. Promote the first AUDIO part
        //     to audioTrackUrl and drop it from the generic media lists.
        if ("VOICE_POST".equalsIgnoreCase(postType)
                && (audioTrackUrl == null || audioTrackUrl.isBlank())) {
            int audioIdx = mediaTypes.indexOf("AUDIO");
            if (audioIdx >= 0) {
                audioTrackUrl = mediaUrls.remove(audioIdx);
                mediaTypes.remove(audioIdx);
                mediaIds.remove(audioIdx);
            }
        }

        // 3) Persist the post. On any DB failure, clean up storage so we never
        //    leave orphaned files paid-for in R2 but not addressable from any post.
        try {
            CassandraPostService.CreatePostCommand authed =
                    new CassandraPostService.CreatePostCommand(
                            user.getId(), postType, visibility, textContent,
                            audioTrackUrl, audioTrackName,
                            locationName, locationLat, locationLng,
                            sharedPostId, shareLink,
                            mediaUrls, mediaTypes, mediaIds, thumbnailUrl, soundId, topicId);
            PostByIdEntity created = postService.createPost(authed);
            return ResponseEntity.created(java.net.URI.create("/api/v1/posts/" + created.getId()))
                    .body(hydrator.hydrate(created));
        } catch (ak.dev.nibras.app.common.exception.AppException e) {
            for (var r : ingested) mediaIngest.rollback(r);
            throw e;   // validation (e.g. an unusable topic) keeps its 400, files are rolled back
        } catch (Exception e) {
            for (var r : ingested) mediaIngest.rollback(r);
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                    .body(Map.of("error", PostMessages.POST_CREATE_FAILED,
                            "message", String.valueOf(e.getMessage()),
                            "rolledBackFiles", ingested.size()));
        }
    }

    /** Legacy media-type bucket the post rows/DTOs already use. */
    private static String legacyMediaType(ak.dev.nibras.app.media.enums.MediaKind kind) {
        return switch (kind) {
            case IMAGE -> "IMAGE";
            case VIDEO -> "VIDEO";
            case AUDIO -> "AUDIO";
            case FILE -> "OTHER";
        };
    }

    private static String paramOr(MultipartHttpServletRequest req, String name, String fallback) {
        String v = req.getParameter(name);
        return (v == null || v.isBlank()) ? fallback : v;
    }

    private static Integer parseInt(String s) {
        if (s == null || s.isBlank()) return null;
        try { return Integer.parseInt(s.trim()); }
        catch (NumberFormatException e) {
            throw new ak.dev.nibras.app.common.exception.BadRequestException("topicId must be a number.", "INVALID_TOPIC");
        }
    }

    private static Double parseDouble(String s) {
        if (s == null || s.isBlank()) return null;
        try { return Double.parseDouble(s); } catch (NumberFormatException e) { return null; }
    }

    private static UUID parseUuid(String s) {
        if (s == null || s.isBlank()) return null;
        try { return UUID.fromString(s); } catch (IllegalArgumentException e) { return null; }
    }

    @GetMapping("/{id}")
    public ResponseEntity<PostResponse> get(@PathVariable UUID id) {
        PostByIdEntity post = postService.getById(id);
        if (post == null) return ResponseEntity.notFound().build();
        // Takedown enforcement on the point read: a non-PUBLISHED post is
        // visible only to its author and platform admins (appeal/restore UX).
        // A deleted post is gone for its author too; admins keep access for
        // reports and moderation history.
        if (post.getStatus() != null && !"PUBLISHED".equalsIgnoreCase(post.getStatus())) {
            var viewer = ak.dev.nibras.app.security.SecurityUtils.getCurrentUser().orElse(null);
            boolean admin = viewer != null && viewer.getRole() == ak.dev.nibras.app.user.enums.Role.ADMIN;
            boolean privileged = admin || (viewer != null
                    && viewer.getId().equals(post.getAuthorId())
                    && !CassandraPostService.DELETED.equals(post.getStatus()));
            if (!privileged) return ResponseEntity.notFound().build();
        }
        if (!privateAccounts.canSee(currentViewer(), post.getAuthorId())) return ResponseEntity.notFound().build();
        // The author's audience ("Only me", "Followers"): anyone outside it gets the same 404 as a missing post, so
        // the post's existence is not revealed. Admins keep access for reports and moderation, as above.
        if (!inAudience(currentViewer(), post)) {
            var viewer = ak.dev.nibras.app.security.SecurityUtils.getCurrentUser().orElse(null);
            if (viewer == null || viewer.getRole() != ak.dev.nibras.app.user.enums.Role.ADMIN) return ResponseEntity.notFound().build();
        }
        return ResponseEntity.ok(hydrator.hydrate(post));
    }

    /**
     * Edit a post. Author-only, strict (docs/post-actions/DESIGN.md).
     *
     * <p>The body holds ONLY the fields the post's type allows ({@code caption|text}, {@code tags}, {@code mentions},
     * {@code location}, {@code visibility}, {@code commentsOff}, {@code layout}, {@code removeMediaId}, {@code coverUrl}); a locked or
     * unknown field answers {@code 400 FIELD_NOT_EDITABLE} with the field names and changes nothing. The photo or video file never
     * changes. Optional header {@code If-Match: "<version>"}: a different version answers {@code 409 VERSION_CONFLICT}; without it the
     * last write wins. A user id in the body is ignored. {@code 429} past 30 edits a minute. Answers the post with its new
     * {@code version} (also as the {@code ETag}) and {@code editedAt}; followers are not notified, newly mentioned people are, once.</p>
     */
    @PatchMapping("/{id}")
    public ResponseEntity<PostResponse> editPost(@PathVariable UUID id,
                                                 @RequestBody com.fasterxml.jackson.databind.JsonNode body,
                                                 @RequestHeader(value = "If-Match", required = false) String ifMatch,
                                                 @AuthenticationPrincipal User user) {
        if (user == null) throw new UnauthorizedException(PostMessages.AUTH_REQUIRED_MSG);
        PostResponse out = postActions.edit(user.getId(), id, body, ifMatch);
        ResponseEntity.BodyBuilder ok = ResponseEntity.ok();
        if (out != null && out.version() != null) ok.eTag(ak.dev.nibras.app.common.web.Versions.etag(out.version()));
        return ok.body(out);
    }

    /**
     * 404 for a post that does not exist or was deleted: nothing can be liked,
     * saved, shared, viewed or commented on it.
     */
    private void requireLivePost(UUID postId) {
        PostByIdEntity post = postService.getById(postId);
        UUID viewer = currentViewer();
        if (post == null || CassandraPostService.DELETED.equals(post.getStatus()) || "REMOVED".equalsIgnoreCase(post.getStatus())
                || !privateAccounts.canSee(viewer, post.getAuthorId())
                || !inAudience(viewer, post)) {
            throw new ak.dev.nibras.app.common.exception.ResourceNotFoundException("Post", "id", postId);
        }
    }

    /**
     * Delete a post — only the author may delete their own post (docs/post-actions/DESIGN.md). The post is soft-deleted: it
     * disappears for everyone at once and lives 30 days in "Recently deleted" (restore, or delete forever). Idempotent: a post the
     * author already deleted answers 204 again; an unknown one 404; somebody else's 403 (nothing changes); one a moderator removed or
     * holds 403 (the author cannot destroy the evidence). 429 past 30 deletes a minute.
     */
    @DeleteMapping("/{id}")
    public ResponseEntity<Void> deletePost(@PathVariable UUID id,
                                           @AuthenticationPrincipal User user) {
        if (user == null) throw new UnauthorizedException(PostMessages.AUTH_REQUIRED_MSG);
        // DELETE is the author's; an ADMIN removes content through POST /api/v1/admin/content/posts/{id}/remove (reason + audit).
        postActions.delete(user.getId(), id);
        return ResponseEntity.noContent().build();
    }

    /**
     * Live event stream for a single post — reactions, comments, view/save/share
     * counter updates. Mirrors the SSE pattern used by Q&A and research.
     */
    @GetMapping(value = "/{id}/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter streamPost(@PathVariable UUID id,
                                 @RequestParam(value = "token", required = false) String token,
                                 @AuthenticationPrincipal User user,
                                 HttpServletResponse response) {
        UUID viewerId = user != null ? user.getId() : null;
        PostByIdEntity streamed = postService.getById(id);

        // EventSource can't send Authorization headers — accept ?token=<jwt>
        // as a fallback, matching NotificationController/UserActivityController.
        if (viewerId == null && StringUtils.hasText(token)) {
            try {
                if (jwtTokenProvider.validateToken(token)
                        && "ACCESS".equals(jwtTokenProvider.getTokenType(token))) {
                    viewerId = jwtTokenProvider.getUserIdFromToken(token);
                }
            } catch (Exception ex) {
                log.warn("[POST-SSE] Invalid token supplied via query param: {}", ex.getMessage());
            }
        }

        // A private account's post streams only to its owner and approved followers (after the token fallback,
        // so an EventSource-authenticated follower is recognised).
        if (streamed != null && (!readableStatus(streamed, viewerId)
                || !privateAccounts.canSee(viewerId, streamed.getAuthorId()) || !inAudience(viewerId, streamed))) {
            throw new ak.dev.nibras.app.common.exception.ResourceNotFoundException("Post", "id", id);
        }

        // Anon viewers are still allowed (post stream is public) — only set
        // anti-buffering headers; subscribe with viewerId=null is fine.
        response.setHeader("X-Accel-Buffering", "no");
        response.setHeader("Cache-Control", "no-cache, no-store, must-revalidate");
        response.setHeader("Connection", "keep-alive");

        return postRealtimeService.subscribe(id, viewerId);
    }

    /** Profile feed — newest first, cursor-paginated. */
    @GetMapping("/by-author/{authorId}")
    public List<FeedItemResponse> profileFeed(@PathVariable UUID authorId,
                                              @RequestParam(defaultValue = "20") int pageSize,
                                              @RequestParam(required = false) Instant cursor) {
        int size = Pages.clamp(pageSize);
        // Rows the viewer may not see ("Only me", "Followers" without following, held or deleted posts) are dropped
        // while hydrating. Clients read a short page as the end of the profile, so keep reading until the page is
        // full or the author's posts run out — bounded, so a profile of hidden posts costs a few reads, not a scan.
        List<FeedItemResponse> out = new ArrayList<>(size);
        Instant at = cursor;
        for (int round = 0; round < PROFILE_FILL_ROUNDS && out.size() < size; round++) {
            List<PostByAuthorEntity> raw = at == null
                    ? postService.profileFeed(authorId, size)
                    : postService.profileFeedAfter(authorId, at, size);
            if (raw == null || raw.isEmpty()) break;
            for (FeedItemResponse item : hydrator.hydrateProfileFeed(raw)) {
                if (out.size() < size) out.add(item);
            }
            if (raw.size() < size) break;
            at = raw.get(raw.size() - 1).getCreatedAt();
        }
        return out;
    }

    /** How many raw pages one profile page may read to fill itself past hidden posts. */
    static final int PROFILE_FILL_ROUNDS = 5;

    /**
     * Home timeline — ranked by default (multi-stage pipeline: candidate
     * generation → safety filter → engagement/affinity/freshness scoring →
     * diversity re-rank). {@code ?ranked=false} restores the pure
     * chronological fanout read.
     *
     * <p>Path aliases: {@code /feed} (canonical) and {@code /feed/cursor}
     * (legacy URL preserved from the pre-Cassandra controller so the
     * frontend works without changes). Both accept the same params and both
     * keep the bare-array response shape. Ranked pages are tail-pinned
     * (oldest timeline item last) so legacy clients that derive
     * {@code ?cursor=} from the last element keep paginating correctly.
     * New clients should prefer {@code GET /feed/home}, which adds an
     * explicit {@code nextCursor}.</p>
     */
    @GetMapping({"/feed", "/feed/cursor"})
    public List<FeedItemResponse> homeFeed(@RequestParam(required = false) UUID userId,
                                           @RequestParam(defaultValue = "20") int pageSize,
                                           @RequestParam(defaultValue = "20") int limit,
                                           @RequestParam(required = false) Instant cursor,
                                           @RequestParam(defaultValue = "true") boolean ranked,
                                           @AuthenticationPrincipal User user) {
        int size = Pages.clamp(limit > 0 ? limit : pageSize);
        // Prefer the JWT principal; fall back to ?userId= for legacy clients.
        UUID viewer = user != null ? user.getId() : userId;
        if (viewer == null) return List.of();
        if (!ranked) {
            return hydrator.hydrateHomeFeed(cursor == null
                    ? feedService.homeFeed(viewer, size)
                    : feedService.homeFeedAfter(viewer, cursor, size));
        }
        List<FeedItemResponse> page = HomeFeedService.pinOldestTimelineLast(
                homeFeedService.rankedHomeFeed(viewer, size, cursor).items());
        logFeedImpressions(viewer, page, "home", cursor == null);
        return page;
    }

    /**
     * Composite home feed (v2, canonical for new clients): ranked items +
     * an explicit {@code nextCursor} — one request renders the whole home
     * screen. Auth required (a home feed is inherently personal);
     * anonymous callers get an empty page.
     */
    @GetMapping("/feed/home")
    public ak.dev.nibras.app.post.dto.HomeFeedResponse homeFeedComposite(
            @RequestParam(defaultValue = "20") int pageSize,
            @RequestParam(required = false) Instant cursor,
            @RequestParam(defaultValue = "true") boolean ranked,
            @AuthenticationPrincipal User user) {
        if (user == null) {
            return new ak.dev.nibras.app.post.dto.HomeFeedResponse(List.of(), null, ranked);
        }
        int size = Pages.clamp(pageSize);
        if (!ranked) {
            // "Latest": still chronological, but merged by time with the
            // public-content discovery pool — see HomeFeedService.latestFeed.
            HomeFeedService.RankedFeed latest = homeFeedService.latestFeed(user.getId(), size, cursor);
            logFeedImpressions(user.getId(), latest.items(), "latest", cursor == null);
            return new ak.dev.nibras.app.post.dto.HomeFeedResponse(
                    latest.items(), latest.nextCursor(), false);
        }
        HomeFeedService.RankedFeed feed = homeFeedService.rankedHomeFeed(user.getId(), size, cursor);
        logFeedImpressions(user.getId(), feed.items(), "home", cursor == null);
        return new ak.dev.nibras.app.post.dto.HomeFeedResponse(
                feed.items(), feed.nextCursor(), true);
    }

    /**
     * Global reels — today's UTC day bucket by default.
     * Path aliases: {@code /reels} (canonical) and {@code /feed/reels} (legacy).
     * Accepts both {@code pageSize} (canonical) and {@code size/page} (legacy).
     */
    @GetMapping({"/reels", "/feed/reels"})
    public List<FeedItemResponse> reels(@RequestParam(required = false) String day,
                                        @RequestParam(defaultValue = "20") int pageSize,
                                        @RequestParam(defaultValue = "20") int size,
                                        @RequestParam(defaultValue = "0")  int page) {
        int effective = Pages.clamp(size > 0 ? size : pageSize);
        String bucket = day != null ? day : LocalDate.now(ZoneOffset.UTC).toString();
        return hydrator.hydrateReels(postService.reelsForDay(bucket, effective));
    }

    /**
     * Reels from accounts the viewer follows, newest first.
     * Parallel fan-in from posts_by_author per followed author; merge-sorted.
     * Requires auth — returns empty list for anonymous callers.
     */
    @GetMapping("/reels/following")
    public List<FeedItemResponse> followingReels(@RequestParam(defaultValue = "20") int pageSize,
                                                 @RequestParam(required = false) Instant cursor,
                                                 @AuthenticationPrincipal User user) {
        if (user == null) return List.of();
        return hydrator.hydrateProfileFeed(
                reelFeedService.followingReels(user.getId(), Pages.clamp(pageSize), cursor));
    }

    /**
     * The Following tab's badge: how many reels from followed accounts the
     * viewer has NOT watched yet. "New" = posted within the last
     * {@value #NEW_REEL_DAYS} days and no watch session by this viewer
     * ({@code POST /{id}/reels/view} — a plain view does not count). Built from
     * the same per-author fan-in as {@code /reels/following} (newest
     * {@value #NEW_REEL_SCAN}), hydrated so removed / held reels are not
     * counted, minus the viewer's recent watch slice. The ids ride along so a
     * client can strike a reel the moment it is watched instead of asking
     * again. Anonymous callers get zero, not 401.
     */
    @GetMapping("/reels/following/new-count")
    public NewFollowingReelsResponse newFollowingReels(@AuthenticationPrincipal User user) {
        if (user == null) return NewFollowingReelsResponse.empty();
        Instant since = Instant.now().minus(NEW_REEL_DAYS, ChronoUnit.DAYS);
        List<PostByAuthorEntity> fresh = reelFeedService.followingReels(user.getId(), NEW_REEL_SCAN, null)
                .stream()
                .filter(r -> r.getCreatedAt() != null && r.getCreatedAt().isAfter(since))
                .toList();
        if (fresh.isEmpty()) return new NewFollowingReelsResponse(0, since, List.of());
        Set<UUID> watched = reelViewService.recentlyWatchedPostIds(user.getId(), WATCH_SCAN);
        List<UUID> ids = hydrator.hydrateProfileFeed(fresh).stream()
                .map(FeedItemResponse::id)
                .filter(id -> !watched.contains(id))
                .distinct()
                .toList();
        return new NewFollowingReelsResponse(ids.size(), since, ids);
    }

    /**
     * Engagement-ranked "For You" reel feed.
     * Scores the last 3 days of reels by (reactions×3 + comments×2 + views) ×
     * recency-decay × following-boost(1.5×). No auth required — anonymous
     * callers get global ranking without the following boost.
     */
    @GetMapping("/reels/for-you")
    public List<FeedItemResponse> forYouReels(@RequestParam(defaultValue = "20") int pageSize,
                                              @AuthenticationPrincipal User user) {
        UUID viewerId = user != null ? user.getId() : null;
        return hydrator.hydrateReels(reelFeedService.forYouReels(viewerId, Pages.clamp(pageSize)));
    }

    /**
     * A single author's reels, newest first, cursor-paginated — the per-author
     * Reels tab on a profile. (The general {@code /by-author/{id}} feed includes
     * reels mixed in; this is the reel-only, correctly-paginated slice.)
     */
    @GetMapping("/reels/by-author/{authorId}")
    public List<FeedItemResponse> reelsByAuthor(@PathVariable UUID authorId,
                                                @RequestParam(defaultValue = "20") int pageSize,
                                                @RequestParam(required = false) Instant cursor) {
        int size = Pages.clamp(pageSize);
        return hydrator.hydrateProfileFeed(cursor == null
                ? postService.reelsByAuthor(authorId, size)
                : postService.reelsByAuthorAfter(authorId, cursor, size));
    }

    /**
     * Friend suggestions — already sorted by mutual-count DESC at the table
     * level. Always the CALLER's suggestions: the partition being read is
     * bound to the JWT principal, never a query param, so one user can't
     * browse another user's suggestion graph.
     */
    @GetMapping("/suggestions")
    public List<FriendSuggestionEntity> suggestions(@RequestParam(defaultValue = "20") int limit,
                                                    @AuthenticationPrincipal User user) {
        if (user == null) throw new UnauthorizedException(PostMessages.AUTH_REQUIRED_MSG);
        return suggestionService.topSuggestionsFor(user.getId(), Pages.clamp(limit));
    }

    /** Trigger a recompute of the CALLER's suggestions (e.g. after onboarding). */
    @PostMapping("/suggestions/recompute")
    public ResponseEntity<Void> recompute(@AuthenticationPrincipal User user) {
        if (user == null) throw new UnauthorizedException(PostMessages.AUTH_REQUIRED_MSG);
        suggestionService.recomputeFor(user.getId());
        return ResponseEntity.accepted().build();
    }

    /**
     * Hydrated "People You May Know": candidate identity (username, name,
     * avatar) + composite score + human-readable reason — renderable without
     * a second fetch, unlike the raw {@code GET /suggestions} rows.
     */
    @GetMapping("/suggestions/detailed")
    public List<ak.dev.nibras.app.post.dto.SuggestionResponse> detailedSuggestions(
            @RequestParam(defaultValue = "20") int limit,
            @AuthenticationPrincipal User user) {
        if (user == null) throw new UnauthorizedException(PostMessages.AUTH_REQUIRED_MSG);
        return suggestionService.detailedSuggestionsFor(user.getId(), Pages.clamp(limit));
    }

    /**
     * Dismiss a suggestion ("don't show me this person") — removed now and
     * excluded from every future recompute. Explicit negative feedback per
     * the friend-suggestion pipeline.
     */
    @PostMapping("/suggestions/{candidateId}/dismiss")
    public ResponseEntity<Void> dismissSuggestion(@PathVariable UUID candidateId,
                                                  @AuthenticationPrincipal User user) {
        if (user == null) throw new UnauthorizedException(PostMessages.AUTH_REQUIRED_MSG);
        suggestionService.dismiss(user.getId(), candidateId);
        return ResponseEntity.noContent().build();
    }

    // ── Reactions ────────────────────────────────────────────────────────────

    /** Toggle a like on a post. Returns {liked: true|false} after the toggle. */
    @PostMapping("/{postId}/reactions")
    public ResponseEntity<Map<String, Object>> togglePostReaction(@PathVariable UUID postId,
                                                                  @AuthenticationPrincipal User user) {
        if (user == null) throw new UnauthorizedException(PostMessages.AUTH_REQUIRED_MSG);
        requireLivePost(postId);
        UUID userId = user.getId();
        return ResponseEntity.ok(Map.of("postId", postId, "userId", userId,
                "liked", reactionService.togglePostReaction(postId, userId)));
    }

    /** "Did I like this?" — used by post-detail rendering. */
    @GetMapping("/{postId}/reactions/me")
    public ResponseEntity<Map<String, Object>> hasReacted(@PathVariable UUID postId,
                                                          @AuthenticationPrincipal User user) {
        if (user == null) return ResponseEntity.ok(Map.of("postId", postId, "liked", false));
        UUID userId = user.getId();
        return ResponseEntity.ok(Map.of("postId", postId, "userId", userId,
                "liked", reactionService.hasUserReacted(postId, userId)));
    }

    /** Reaction history for a user (newest first). */
    @GetMapping("/users/{userId}/reactions")
    public List<ReactionByUserEntity> userReactions(@PathVariable UUID userId,
                                                    @RequestParam(defaultValue = "20") int pageSize) {
        UUID viewer = currentViewer();
        boolean owner = viewer != null && viewer.equals(userId);
        boolean accountPrivacyMode = privacyProps != null && "ACCOUNT_PRIVACY".equalsIgnoreCase(privacyProps.getReactionsList());
        // PA-B: reaction history is the owner's own by default; ACCOUNT_PRIVACY mode follows the account's privacy.
        if (!owner && (!accountPrivacyMode || !privateAccounts.canSee(viewer, userId))) {
            throw ak.dev.nibras.app.user.privacy.PrivacyErrors.listOwnerOnly();
        }
        return reactionService.recentForUser(userId, Pages.clamp(pageSize));
    }

    /** Toggle a like on a comment. */
    @PostMapping("/{postId}/comments/{commentId}/reactions")
    public ResponseEntity<Map<String, Object>> toggleCommentReaction(@PathVariable UUID postId,
                                                                     @PathVariable UUID commentId,
                                                                     @AuthenticationPrincipal User user) {
        if (user == null) throw new UnauthorizedException(PostMessages.AUTH_REQUIRED_MSG);
        requireLivePost(postId);
        UUID userId = user.getId();
        return ResponseEntity.ok(Map.of("commentId", commentId, "userId", userId,
                "liked", reactionService.toggleCommentReaction(commentId, postId, userId)));
    }

    /** Explicit unlike a post (idempotent — no-op if not currently liked). */
    @DeleteMapping("/{postId}/reactions")
    public ResponseEntity<Map<String, Object>> deletePostReaction(@PathVariable UUID postId,
                                                                  @AuthenticationPrincipal User user) {
        if (user == null) throw new UnauthorizedException(PostMessages.AUTH_REQUIRED_MSG);
        reactionService.removePostReaction(postId, user.getId());
        return ResponseEntity.ok(Map.of("postId", postId, "liked", false));
    }

    /** Explicit unlike a comment (idempotent — no-op if not currently liked). */
    @DeleteMapping("/{postId}/comments/{commentId}/reactions")
    public ResponseEntity<Map<String, Object>> deleteCommentReaction(@PathVariable UUID postId,
                                                                     @PathVariable UUID commentId,
                                                                     @AuthenticationPrincipal User user) {
        if (user == null) throw new UnauthorizedException(PostMessages.AUTH_REQUIRED_MSG);
        reactionService.removeCommentReaction(commentId, postId, user.getId());
        return ResponseEntity.ok(Map.of("commentId", commentId, "liked", false));
    }

    // ── Views ────────────────────────────────────────────────────────────────

    /** Record a view. Idempotent per user — repeat calls don't inflate the count.
     *  Anonymous viewers get the count back but don't bump it. */
    @PostMapping("/{postId}/views")
    public Map<String, Object> recordView(@PathVariable UUID postId,
                                          @AuthenticationPrincipal User user) {
        requireLivePost(postId);
        if (user == null) {
            return Map.of("postId", postId, "counted", false,
                          "viewCount", viewService.viewCount(postId));
        }
        UUID userId = user.getId();
        boolean counted = viewService.recordView(postId, userId);
        return Map.of("postId", postId, "userId", userId, "counted", counted,
                      "viewCount", viewService.viewCount(postId));
    }

    // ── Comments ─────────────────────────────────────────────────────────────

    public record CreateCommentRequest(String text, String mediaUrl, String mediaType) {}
    public record CreateReplyRequest(String text, String mediaUrl) {}
    public record EditCommentRequest(String text) {}

    /** Create a top-level comment on a post. authorId comes from the JWT. */
    @PostMapping("/{postId}/comments")
    public ResponseEntity<ak.dev.nibras.app.post.dto.CommentResponse> createComment(
            @PathVariable UUID postId,
            @RequestBody CreateCommentRequest body,
            @AuthenticationPrincipal User user) {
        if (user == null) throw new UnauthorizedException(PostMessages.AUTH_REQUIRED_MSG);
        requireLivePost(postId);
        rateLimiter.checkComment(user.getId());
        return ResponseEntity.ok(hydrator.hydrate(
                commentService.createComment(postId, user.getId(),
                        body.text(), body.mediaUrl(), body.mediaType())));
    }

    /**
     * List top-level comments on a post, cursor-paginated. {@code sort=oldest} (default, the original behaviour) is
     * chronological; {@code sort=newest} is newest first; {@code sort=relevant} (feed spec §5.4) puts the viewer's
     * friends first, then the post author, then the best comments — paged with {@code offset} instead of a cursor.
     */
    @GetMapping("/{postId}/comments")
    public List<ak.dev.nibras.app.post.dto.CommentResponse> listComments(
            @PathVariable UUID postId,
            @RequestParam(defaultValue = "20") int pageSize,
            @RequestParam(required = false) Instant cursor,
            @RequestParam(defaultValue = "oldest") String sort,
            @RequestParam(defaultValue = "0") int offset,
            @AuthenticationPrincipal User user) {
        requirePrivacyVisible(postId);
        int size = Pages.clamp(pageSize);
        if ("relevant".equalsIgnoreCase(sort) && user != null) {
            UUID author = postRepo.findById(postId).map(ak.dev.nibras.app.post.cassandra.entity.PostByIdEntity::getAuthorId).orElse(null);
            return hydrator.hydrateComments(commentOrdering.relevant(user.getId(), postId, author, offset, size));
        }
        if ("newest".equalsIgnoreCase(sort)) {
            return hydrator.hydrateComments(commentOrdering.newest(postId, cursor, size));
        }
        return hydrator.hydrateComments(cursor == null
                ? commentService.commentsForPost(postId, size)
                : commentService.commentsForPostAfter(postId, cursor, size));
    }

    /** One page of sorted, filtered comments (docs/fixes/BRIEF.md §6). {@code pinned} is for the first page only. */
    public record CommentPageResponse(List<ak.dev.nibras.app.post.dto.CommentResponse> pinned,
                                      List<ak.dev.nibras.app.post.dto.CommentResponse> items,
                                      String nextCursor, boolean hasMore) {}

    /**
     * Sorted and filtered comments with an opaque cursor: {@code sort=relevant|newest|oldest} (default relevant),
     * {@code scope=all|following|mine} (default all), {@code limit} 1..50 (default 20). Additive: the list endpoint
     * above keeps its bare-list body for older app versions. Unknown values are 400; a cursor for another sort or
     * scope is 400 INVALID_CURSOR. Privacy is checked before any comment is read. Posts have no pinned comments yet,
     * so {@code pinned} is empty.
     */
    @GetMapping("/{postId}/comments/page")
    public CommentPageResponse commentPage(
            @PathVariable UUID postId,
            @RequestParam(required = false) String sort,
            @RequestParam(required = false) String scope,
            @RequestParam(required = false) Integer limit,
            @RequestParam(required = false) String cursor,
            @AuthenticationPrincipal User user) {
        var s = ak.dev.nibras.app.post.comments.CommentCursor.sort(sort);
        var sc = ak.dev.nibras.app.post.comments.CommentCursor.scope(scope);
        if (sc != ak.dev.nibras.app.post.comments.CommentCursor.Scope.ALL && user == null) {
            throw new UnauthorizedException(PostMessages.AUTH_REQUIRED_MSG);
        }
        requirePrivacyVisible(postId);
        var page = commentPager.page(user == null ? null : user.getId(), postId, s, sc,
                ak.dev.nibras.app.post.comments.CommentPager.clampLimit(limit), cursor);
        return new CommentPageResponse(List.of(), hydrator.hydrateComments(page.rows()), page.nextCursor(), page.hasMore());
    }

    /**
     * Reply to a comment. If the target is itself a reply, the new reply lands
     * as a sibling under the same top-level parent (depth-1 rule).
     */
    @PostMapping("/comments/{commentId}/replies")
    public ResponseEntity<ak.dev.nibras.app.post.dto.ReplyResponse> replyTo(
            @PathVariable UUID commentId,
            @RequestBody CreateReplyRequest body,
            @AuthenticationPrincipal User user) {
        if (user == null) throw new UnauthorizedException(PostMessages.AUTH_REQUIRED_MSG);
        requireThreadVisible(commentId);
        rateLimiter.checkComment(user.getId());
        return ResponseEntity.ok(hydrator.hydrate(
                commentService.replyTo(commentId, user.getId(), body.text(), body.mediaUrl())));
    }

    /** List replies under a top-level comment (chronological). */
    @GetMapping("/comments/{commentId}/replies")
    public List<ak.dev.nibras.app.post.dto.ReplyResponse> listReplies(
            @PathVariable UUID commentId,
            @RequestParam(defaultValue = "20") int pageSize) {
        requireThreadVisible(commentId);
        return hydrator.hydrateReplies(commentService.repliesFor(commentId, Pages.clamp(pageSize)));
    }

    /** 404 when a comment's post is hidden from this viewer (private account or the author's audience). */
    private void requireThreadVisible(UUID commentId) {
        UUID postId = commentService.postIdOf(commentId);
        if (postId != null) requirePrivacyVisible(postId);
    }

    /** Edit a comment or reply — only the author can edit. */
    @PatchMapping("/comments/{commentId}")
    public ResponseEntity<Void> editComment(@PathVariable UUID commentId,
                                            @RequestBody EditCommentRequest body,
                                            @AuthenticationPrincipal User user) {
        if (user == null) throw new UnauthorizedException(PostMessages.AUTH_REQUIRED_MSG);
        commentService.editComment(commentId, user.getId(), body.text());
        return ResponseEntity.noContent().build();
    }

    /** Soft-delete a comment or reply — only the author can delete. */
    @DeleteMapping("/comments/{commentId}")
    public ResponseEntity<Void> deleteComment(@PathVariable UUID commentId,
                                              @AuthenticationPrincipal User user) {
        if (user == null) throw new UnauthorizedException(PostMessages.AUTH_REQUIRED_MSG);
        commentService.deleteComment(commentId, user.getId());
        return ResponseEntity.noContent().build();
    }

    // ── Saves ────────────────────────────────────────────────────────────────

    /** Toggle a save (bookmark). Returns {saved: true|false} after the toggle. */
    @PostMapping("/{postId}/saves")
    public ResponseEntity<Map<String, Object>> toggleSave(@PathVariable UUID postId,
                                                          @RequestParam(required = false) String collection,
                                                          @AuthenticationPrincipal User user) {
        if (user == null) throw new UnauthorizedException(PostMessages.AUTH_REQUIRED_MSG);
        requireLivePost(postId);
        UUID userId = user.getId();
        rateLimiter.checkSocial(userId);
        boolean saved = saveService.toggleSave(postId, userId, collection);
        return ResponseEntity.ok(Map.of("postId", postId, "userId", userId, "saved", saved));
    }

    /** "Did I save this?" — used by the post-detail bookmark icon. */
    @GetMapping("/{postId}/saves/me")
    public ResponseEntity<Map<String, Object>> isSaved(@PathVariable UUID postId,
                                                       @AuthenticationPrincipal User user) {
        if (user == null) return ResponseEntity.ok(Map.of("postId", postId, "saved", false));
        UUID userId = user.getId();
        return ResponseEntity.ok(Map.of("postId", postId, "userId", userId,
                "saved", saveService.isSaved(postId, userId)));
    }

    /** Explicit unsave (idempotent — no-op if not currently saved). */
    @DeleteMapping("/{postId}/saves")
    public ResponseEntity<Map<String, Object>> deleteSave(@PathVariable UUID postId,
                                                          @AuthenticationPrincipal User user) {
        if (user == null) throw new UnauthorizedException(PostMessages.AUTH_REQUIRED_MSG);
        if (saveService.isSaved(postId, user.getId())) {
            saveService.toggleSave(postId, user.getId(), null);   // flips true → false
        }
        return ResponseEntity.ok(Map.of("postId", postId, "saved", false));
    }

    /**
     * A user's saved posts (newest first), cursor-paginated.
     *
     * <p>Returns fully-hydrated {@link PostResponse} objects so the frontend
     * gets {@code response[i].id} = the post UUID (not the save row's
     * {@code postId}). Save-context metadata lives on
     * {@code savedAt} and {@code savedCollectionName}.</p>
     *
     * <p>Saves whose underlying post has been hard-deleted are silently
     * dropped from the response.</p>
     */
    @GetMapping("/users/{userId}/saves")
    public List<PostResponse> userSaves(@PathVariable UUID userId,
                                        @RequestParam(defaultValue = "20") int pageSize,
                                        @RequestParam(required = false) Instant cursor) {
        // PA-B: saved posts are private bookmarks — only their owner may list them.
        UUID viewer = currentViewer();
        if (viewer == null || !viewer.equals(userId)) throw ak.dev.nibras.app.user.privacy.PrivacyErrors.listOwnerOnly();
        List<SaveByUserEntity> rows = cursor == null
                ? saveService.savesForUser(userId, Pages.clamp(pageSize))
                : saveService.savesForUserAfter(userId, cursor, Pages.clamp(pageSize));
        return hydrator.hydrateSavedPosts(rows);
    }

    // ── Shares ───────────────────────────────────────────────────────────────

    public record RecordShareRequest(String caption) {}

    /** Record a platform-share event on a post (append-only ledger).
     *  Sharer derived from JWT — body-supplied sharerId is ignored. */
    @PostMapping("/{postId}/shares")
    public ResponseEntity<ShareByPostEntity> recordShare(@PathVariable UUID postId,
                                                         @RequestBody(required = false) RecordShareRequest body,
                                                         @AuthenticationPrincipal User user) {
        if (user == null) throw new UnauthorizedException(PostMessages.AUTH_REQUIRED_MSG);
        requireLivePost(postId);
        rateLimiter.checkSocial(user.getId());
        String caption = body != null ? body.caption() : null;
        return ResponseEntity.ok(shareService.recordShare(postId, user.getId(), caption));
    }

    /** Recent shares on a post — used by the share-stats panel. */
    @GetMapping("/{postId}/shares")
    public List<ShareByPostEntity> shares(@PathVariable UUID postId,
                                          @RequestParam(defaultValue = "20") int pageSize) {
        requirePrivacyVisible(postId);
        return shareService.recentShares(postId, Pages.clamp(pageSize));
    }

    // ── Unified share-link API (parity with research / Q&A) ──────────────────

    /** Preview the unified share-link payload without bumping the counter. */
    @GetMapping("/{postId}/share-link")
    public ResponseEntity<ak.dev.nibras.app.share.ShareLinkInfo> previewShareLink(
            @PathVariable UUID postId,
            jakarta.servlet.http.HttpServletRequest request) {
        requirePrivacyVisible(postId);
        return ResponseEntity.ok(
                shareService.previewShareLink(postId, ak.dev.nibras.app.share.OriginUtil.origin(request)));
    }

    /** Atomically bumps {@code shareCount}, records a share ledger row, and
     *  returns the unified share-link info. Called when the user actually
     *  copies / sends the link. */
    @PostMapping("/{postId}/share")
    public ResponseEntity<ak.dev.nibras.app.share.ShareLinkInfo> share(
            @PathVariable UUID postId,
            @RequestBody(required = false) RecordShareRequest body,
            @AuthenticationPrincipal User user,
            jakarta.servlet.http.HttpServletRequest request) {
        if (user == null) throw new UnauthorizedException(PostMessages.AUTH_REQUIRED_MSG);
        requireLivePost(postId);
        rateLimiter.checkSocial(user.getId());
        String caption = body != null ? body.caption() : null;
        return ResponseEntity.ok(shareService.recordShareLink(
                postId, user.getId(), caption,
                ak.dev.nibras.app.share.OriginUtil.origin(request)));
    }

    /**
     * Impression logging — one {@code feed.impression} analytics event per
     * served page carrying "id@pos:SOURCE" per item. This is the ground
     * truth every feed iteration needs ("log impressions from day one");
     * joins against view/reaction/comment events to derive per-position
     * CTR and skip signals without a dedicated schema. Fail-open by design
     * — the analytics service swallows its own errors.
     */
    private void logFeedImpressions(UUID viewer, List<FeedItemResponse> items,
                                    String surface, boolean firstPage) {
        if (viewer == null || items == null || items.isEmpty()) return;
        StringBuilder sb = new StringBuilder(items.size() * 48);
        for (int i = 0; i < items.size(); i++) {
            FeedItemResponse it = items.get(i);
            if (it.id() == null) continue;
            if (sb.length() > 0) sb.append(',');
            sb.append(it.id()).append('@').append(i);
            if (it.source() != null) sb.append(':').append(it.source());
        }
        analyticsEvents.record("feed.impression", viewer, "feed", surface,
                Map.of("page", firstPage ? "0" : "n",
                       "items", sb.toString()));
    }
}
