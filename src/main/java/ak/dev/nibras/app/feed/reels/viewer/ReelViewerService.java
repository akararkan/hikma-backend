package ak.dev.nibras.app.feed.reels.viewer;

import ak.dev.nibras.app.chat.dto.request.SendMessageRequest;
import ak.dev.nibras.app.chat.enums.MessageType;
import ak.dev.nibras.app.chat.service.MessageService;
import ak.dev.nibras.app.common.cache.RateLimiter;
import ak.dev.nibras.app.feed.FeedActions;
import ak.dev.nibras.app.feed.api.FeedDtos.FeedbackRequest;
import ak.dev.nibras.app.feed.core.ActionType;
import ak.dev.nibras.app.feed.ranking.CommentOrdering;
import ak.dev.nibras.app.feed.reels.ReelDtos.ReelCard;
import ak.dev.nibras.app.feed.reels.ReelEngineService;
import ak.dev.nibras.app.feed.reels.viewer.ReelViewerDtos.*;
import ak.dev.nibras.app.feed.social.FeedSignals;
import ak.dev.nibras.app.post.cassandra.entity.CommentByPostEntity;
import ak.dev.nibras.app.post.cassandra.entity.CommentLookupEntity;
import ak.dev.nibras.app.post.cassandra.entity.PostByIdEntity;
import ak.dev.nibras.app.post.cassandra.repository.CommentByPostRepository;
import ak.dev.nibras.app.post.cassandra.repository.CommentLookupRepository;
import ak.dev.nibras.app.post.cassandra.repository.PostCounterRepository;
import ak.dev.nibras.app.post.cassandra.service.CassandraCommentService;
import ak.dev.nibras.app.post.cassandra.service.CassandraPostService;
import ak.dev.nibras.app.post.cassandra.service.CassandraReactionService;
import ak.dev.nibras.app.post.cassandra.service.CassandraSaveService;
import ak.dev.nibras.app.post.cassandra.service.CassandraShareService;
import ak.dev.nibras.app.post.cassandra.service.PostHydrator;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.function.Supplier;

/**
 * The Reels viewer's actions (spec §5, §7, §8, §9.2). Reels are posts of type REEL, so every action reuses the post
 * system (likes, saves, shares, comments, moderation, deletion) instead of duplicating it; only what posts do not
 * have lives here (reposts, creator settings, pins, insights).
 *
 * <ul>
 *   <li><b>Idempotent.</b> PUT/DELETE converge on a state; the optional {@code Idempotency-Key} replays the first
 *       answer of a POST (share, comment) instead of acting twice.</li>
 *   <li><b>Visible first.</b> Every action resolves the reel through the engine's hard gate
 *       ({@link ReelEngineService#single}) — a hidden, held, blocked or deleted reel answers {@code REEL_UNAVAILABLE}.</li>
 *   <li><b>Rate-limited</b> per user (spam taps and bots).</li>
 * </ul>
 */
@Slf4j
@Service
public class ReelViewerService {

    private final ReelEngineService engine;
    private final ReelMetaStore meta;
    private final ReelViewerProperties props;
    private final CassandraReactionService reactions;
    private final CassandraSaveService saves;
    private final CassandraShareService shares;
    private final CassandraCommentService comments;
    private final CassandraPostService postService;
    private final CommentOrdering ordering;
    private final CommentByPostRepository commentRows;
    private final CommentLookupRepository commentLookup;
    private final PostCounterRepository counters;
    private final PostHydrator hydrator;
    private final FeedSignals signals;
    private final ObjectProvider<FeedActions> feedActions;
    private final ObjectProvider<MessageService> chat;
    private final RateLimiter rateLimiter;
    private final StringRedisTemplate redis;
    private final ObjectMapper json;
    private final NamedParameterJdbcTemplate jdbc;
    /** v2 extras (optional beans so the v1 wiring and its tests keep working). */
    private ObjectProvider<SaveCollectionService> collections;
    private ObjectProvider<ak.dev.nibras.app.post.cassandra.service.CassandraStoryService> stories;
    private ObjectProvider<ReelSharePageController> sharePage;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setExtras(ObjectProvider<SaveCollectionService> collections,
                   ObjectProvider<ak.dev.nibras.app.post.cassandra.service.CassandraStoryService> stories,
                   ObjectProvider<ReelSharePageController> sharePage) {
        this.collections = collections; this.stories = stories; this.sharePage = sharePage;
    }

    private ObjectProvider<ak.dev.nibras.app.settings.safety.service.ReportService> reportService;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setReportService(ObjectProvider<ak.dev.nibras.app.settings.safety.service.ReportService> reportService) {
        this.reportService = reportService;
    }

    /** The viewer's reaction type (heart / fired heart). An unlike clears it, so the next like starts as a plain heart. */
    private ObjectProvider<ak.dev.nibras.app.feed.store.ReactionTypeStore> reactionTypes;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setReactionTypes(ObjectProvider<ak.dev.nibras.app.feed.store.ReactionTypeStore> reactionTypes) {
        this.reactionTypes = reactionTypes;
    }

    public ReelViewerService(ReelEngineService engine, ReelMetaStore meta, ReelViewerProperties props,
                             CassandraReactionService reactions, CassandraSaveService saves, CassandraShareService shares,
                             CassandraCommentService comments, CassandraPostService postService, CommentOrdering ordering,
                             CommentByPostRepository commentRows, CommentLookupRepository commentLookup,
                             PostCounterRepository counters, PostHydrator hydrator, FeedSignals signals,
                             ObjectProvider<FeedActions> feedActions, ObjectProvider<MessageService> chat,
                             RateLimiter rateLimiter, StringRedisTemplate redis, ObjectMapper json,
                             NamedParameterJdbcTemplate jdbc) {
        this.engine = engine; this.meta = meta; this.props = props; this.reactions = reactions; this.saves = saves;
        this.shares = shares; this.comments = comments; this.postService = postService; this.ordering = ordering;
        this.commentRows = commentRows; this.commentLookup = commentLookup; this.counters = counters;
        this.hydrator = hydrator; this.signals = signals; this.feedActions = feedActions; this.chat = chat;
        this.rateLimiter = rateLimiter; this.redis = redis; this.json = json; this.jdbc = jdbc;
    }

    // ═════════════════════════════════════════════════════════════════════════
    //  Read
    // ═════════════════════════════════════════════════════════════════════════

    public ReelCard get(UUID viewer, UUID reelId) {
        return engine.single(viewer, reelId).orElseThrow(ReelViewerException::unavailable);
    }

    /** Pinned reels of a profile, visible to this viewer, in pin order. */
    public List<ReelCard> pinned(UUID viewer, UUID authorId) {
        List<ReelCard> out = new ArrayList<>();
        for (UUID id : meta.pinnedOf(authorId)) engine.single(viewer, id).ifPresent(out::add);
        return out;
    }

    // ═════════════════════════════════════════════════════════════════════════
    //  Like / save / repost
    // ═════════════════════════════════════════════════════════════════════════

    public LikeResult like(UUID viewer, UUID reelId, boolean on) {
        visible(viewer, reelId);
        limitAction(viewer);
        if (on) reactions.addPostReaction(reelId, viewer);
        else {
            reactions.removePostReaction(reelId, viewer);
            clearReactionType(reelId, viewer);
        }
        return new LikeResult(reactions.hasUserReacted(reelId, viewer), likeCount(reelId));
    }

    private void clearReactionType(UUID reelId, UUID viewer) {
        if (reactionTypes == null || viewer == null) return;
        try {
            ak.dev.nibras.app.feed.store.ReactionTypeStore store = reactionTypes.getIfAvailable();
            if (store != null) store.clear(reelId, viewer);
        } catch (Exception e) {
            log.debug("[REELS] reaction type clear skipped for {}: {}", reelId, e.getClass().getSimpleName());
        }
    }

    public SaveResult save(UUID viewer, UUID reelId, boolean on, String collection) {
        visible(viewer, reelId);
        limitAction(viewer);
        boolean saved = saves.isSaved(reelId, viewer);
        SaveCollectionService sc = collections == null ? null : collections.getIfAvailable();
        String folder = collection == null || collection.isBlank() ? null
                : sc != null ? SaveCollectionService.normalize(collection) : collection.strip();
        if (folder != null && folder.length() > 64) folder = folder.substring(0, 64);
        if (on && !saved) {
            if (sc != null && folder != null) sc.ensure(viewer, folder);
            saves.toggleSave(reelId, viewer, folder);
            signals.saved(viewer, reelId);
        } else if (on && folder != null && sc != null) {
            sc.move(viewer, reelId, folder);                  // already saved: PUT with a collection moves it (v2 §B)
        } else if (!on && saved) saves.toggleSave(reelId, viewer, null);
        return new SaveResult(saves.isSaved(reelId, viewer), counterOf(reelId, "save"));
    }

    public RepostResult repost(UUID viewer, UUID reelId, boolean on) {
        if (!props.getRepost().isEnabled()) throw new ReelViewerException(HttpStatus.FORBIDDEN, "REPOST_DISABLED", "Reposts are turned off.");
        ReelCard c = visible(viewer, reelId);
        UUID author = c.creator() == null ? null : c.creator().id();
        if (on) {
            if (viewer.equals(author)) throw new ReelViewerException(HttpStatus.UNPROCESSABLE_ENTITY, "REPOST_OWN", "You can't repost your own reel.");
            ReelMetaStore.Meta m = meta.one(reelId).orElse(null);
            if (m != null && !m.shareAllowed()) throw new ReelViewerException(HttpStatus.FORBIDDEN, "REPOST_DISABLED", "The creator turned off sharing for this reel.");
            limitAction(viewer);
            // the friend-activity layer turns a repost into "Reposted by" social proof and a Friends-tab entry
            if (meta.repost(reelId, viewer, author)) safe(() -> signals.shared(viewer, reelId, false));
        } else {
            limitAction(viewer);
            if (meta.unrepost(reelId, viewer)) safe(() -> signals.entityActionRevoked(viewer, reelId, ActionType.SHARE, null));
        }
        boolean now = meta.repostedBy(viewer, List.of(reelId)).contains(reelId);
        return new RepostResult(now, meta.repostCounts(List.of(reelId)).getOrDefault(reelId, 0L));
    }

    // ═════════════════════════════════════════════════════════════════════════
    //  Share / not interested
    // ═════════════════════════════════════════════════════════════════════════

    public ShareResult share(UUID viewer, UUID reelId, ShareRequest req, String idemKey) {
        return idempotent(viewer, "share:" + reelId, idemKey, ShareResult.class, () -> doShare(viewer, reelId, req));
    }

    private ShareResult doShare(UUID viewer, UUID reelId, ShareRequest req) {
        visible(viewer, reelId);
        ReelMetaStore.Meta m = meta.one(reelId).orElse(null);
        if (m != null && !m.shareAllowed() && !viewer.equals(m.authorId())) {
            throw new ReelViewerException(HttpStatus.FORBIDDEN, "SHARE_DISABLED", "The creator turned off sharing for this reel.");
        }
        rateLimiter.check("reel-share", viewer, props.getLimits().getSharesPerMinute(), Duration.ofMinutes(1));
        String target = req == null || req.target() == null ? "LINK" : req.target().trim().toUpperCase(Locale.ROOT);
        if (!Set.of("CHAT", "STORY", "LINK", "SYSTEM").contains(target)) {
            throw new ReelViewerException(HttpStatus.BAD_REQUEST, "SHARE_TARGET_INVALID", "Unknown share target.");
        }
        String link = link(reelId);
        List<UUID> sent = new ArrayList<>(), failed = new ArrayList<>();
        if ("CHAT".equals(target)) {
            List<UUID> convs = req.conversationIds() == null ? List.of() : req.conversationIds().stream().filter(Objects::nonNull).distinct().toList();
            if (convs.isEmpty()) throw new ReelViewerException(HttpStatus.BAD_REQUEST, "SHARE_TARGET_INVALID", "Pick at least one chat.");
            if (convs.size() > props.getLimits().getMaxShareTargets()) {
                throw new ReelViewerException(HttpStatus.BAD_REQUEST, "SHARE_TOO_MANY_TARGETS",
                        "You can send to at most " + props.getLimits().getMaxShareTargets() + " chats at once.");
            }
            MessageService ms = chat.getIfAvailable();
            String note = req.note() == null ? "" : req.note().strip();
            if (note.length() > 1000) note = note.substring(0, 1000);
            for (UUID conv : convs) {
                try {
                    // a reel card in chat = the reel link; clients render /reels/{id} links as cards (docs §5)
                    SendMessageRequest msg = new SendMessageRequest();
                    msg.setType(MessageType.TEXT);
                    msg.setClientNonce(nonce(viewer, reelId, conv));
                    msg.setBody(note.isEmpty() ? link : note + "\n" + link);
                    if (ms == null) throw new IllegalStateException("chat unavailable");
                    ms.send(conv, viewer, msg);
                    sent.add(conv);
                } catch (Exception e) {
                    log.debug("[REELS-VIEWER] share to chat {} failed: {}", conv, e.getMessage());
                    failed.add(conv);                         // not a member, blocked, permissions — neutral failure
                }
            }
            if (sent.isEmpty()) return new ShareResult(counterOf(reelId, "share"), link, sent, failed);
        }
        UUID storyId = "STORY".equals(target) ? shareToStory(viewer, reelId, req, link) : null;
        try {
            shares.recordShare(reelId, viewer, null);         // counts the share, notifies, feeds the engine
        } catch (Exception e) {
            log.debug("[REELS-VIEWER] share record failed for {}: {}", reelId, e.getMessage());
        }
        return new ShareResult(counterOf(reelId, "share"), link, sent, failed, storyId);
    }

    public NotInterestedResult notInterested(UUID viewer, UUID reelId, NotInterestedRequest req) {
        ReelCard c = visible(viewer, reelId);
        String scope = req == null || req.scope() == null ? "REEL" : req.scope().trim().toUpperCase(Locale.ROOT);
        String feedScope = "CREATOR".equals(scope) ? "AUTHOR" : "POST";
        if (!"REEL".equals(scope) && !"CREATOR".equals(scope)) {
            throw new ReelViewerException(HttpStatus.BAD_REQUEST, "NOT_INTERESTED_SCOPE_INVALID", "scope must be REEL or CREATOR.");
        }
        FeedActions fa = feedActions.getIfAvailable();
        if (fa == null) {   // never answer 200 for something that was not saved
            throw new ReelViewerException(HttpStatus.SERVICE_UNAVAILABLE, "FEEDBACK_UNAVAILABLE", "Couldn't save that right now. Try again.");
        }
        if ("CREATOR".equals(scope) && viewer.equals(c.creator() == null ? null : c.creator().id())) {
            throw new ReelViewerException(HttpStatus.BAD_REQUEST, "NOT_INTERESTED_OWN_REEL", "You can't hide your own reels.");
        }
        Map<String, Object> r = fa.feedback(viewer, new FeedbackRequest(reelId.toString(), "NOT_INTERESTED", feedScope,
                "CREATOR".equals(scope) ? "NOT_INTERESTED_AUTHOR" : null, "REELS", "POST"));
        Object id = r == null ? null : r.getOrDefault("feedbackId", r.get("id"));
        return new NotInterestedResult(id == null ? null : String.valueOf(id), scope);
    }

    /** The reasons the Report sheet offers, in display order (i18n keys {@code report.reason.<code>}). */
    public List<ReportReasonDto> reportReasons() {
        List<ReportReasonDto> out = new ArrayList<>();
        for (ak.dev.nibras.app.settings.safety.enums.ReportReason r : ak.dev.nibras.app.settings.safety.enums.ReportReason.values()) {
            out.add(new ReportReasonDto(r.name(), "report.reason." + r.name().toLowerCase(Locale.ROOT)));
        }
        return out;
    }

    /**
     * Report a reel (spec §5.8): the reel must be visible to the reporter (a hidden or deleted reel is 404 like every
     * other action), the report goes to the normal safety queue, and the reel is hidden for THIS viewer at once.
     */
    public ReportResult report(UUID viewer, UUID reelId, ReportRequest req) {
        ReelCard c = visible(viewer, reelId);
        UUID creator = c.creator() == null ? null : c.creator().id();
        if (viewer.equals(creator)) {
            throw new ReelViewerException(HttpStatus.BAD_REQUEST, "REPORT_OWN_REEL", "You can't report your own reel.");
        }
        ak.dev.nibras.app.settings.safety.enums.ReportReason reason;
        try {
            reason = ak.dev.nibras.app.settings.safety.enums.ReportReason.valueOf(
                    req == null || req.reason() == null ? "" : req.reason().trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw new ReelViewerException(HttpStatus.BAD_REQUEST, "REPORT_REASON_INVALID", "Choose one of the listed reasons.");
        }
        ak.dev.nibras.app.settings.safety.service.ReportService rs = reportService == null ? null : reportService.getIfAvailable();
        if (rs == null) throw new ReelViewerException(HttpStatus.SERVICE_UNAVAILABLE, "REPORT_UNAVAILABLE", "Reporting is unavailable right now.");
        ak.dev.nibras.app.settings.safety.entity.Report r = rs.submit(viewer,
                ak.dev.nibras.app.settings.safety.enums.ReportTargetType.POST, reelId, null, reason,
                req == null ? null : req.details());
        boolean hidden = false;
        FeedActions fa = feedActions.getIfAvailable();
        if (fa != null) {
            try {
                fa.feedback(viewer, new FeedbackRequest(reelId.toString(), "REPORT", "POST", null, "REELS", "POST"));
                hidden = true;
            } catch (Exception e) { log.debug("[REELS] hide-after-report skipped: {}", e.getMessage()); }
        }
        return new ReportResult(String.valueOf(r.getId()), reason.name(), hidden, creator != null, creator == null ? null : creator.toString());
    }

    // ═════════════════════════════════════════════════════════════════════════
    //  Comments (the post comment system, with the creator's reel settings)
    // ═════════════════════════════════════════════════════════════════════════

    public CommentsPage listComments(UUID viewer, UUID reelId, String sort, String cursor, int offset, int limit) {
        ReelCard c = visible(viewer, reelId);
        UUID author = c.creator() == null ? null : c.creator().id();
        int size = Math.max(1, Math.min(limit, 50));
        ReelMetaStore.Meta m = meta.one(reelId).orElse(ReelMetaStore.Meta.defaults(reelId, author));
        boolean top = sort == null || "top".equalsIgnoreCase(sort) || "relevant".equalsIgnoreCase(sort);
        List<CommentByPostEntity> rows;
        String next = null;
        if (top) {
            rows = ordering.relevant(viewer, reelId, author, Math.max(0, offset), size);
            if (rows.size() == size) next = "o" + (Math.max(0, offset) + size);
        } else {
            Instant before = cursor == null || cursor.isBlank() ? null : parseInstant(cursor);
            rows = ordering.newest(reelId, before, size);
            if (rows.size() == size) next = rows.get(rows.size() - 1).getCreatedAt().toString();
        }
        List<Object> hydrated = new ArrayList<>(hydrator.hydrateComments(rows));
        // the pinned comment leads the first page (spec §7.1 creator tools)
        boolean firstPage = top ? offset <= 0 : (cursor == null || cursor.isBlank());
        UUID pinned = m.pinnedCommentId();
        List<Map<String, Object>> items = new ArrayList<>();
        UUID featured = top && !rows.isEmpty() ? rows.get(0).getCommentId() : null;
        if (pinned != null && firstPage) {
            Map<String, Object> p = pinnedRow(pinned, reelId);
            if (p != null) { p.put("pinned", true); p.put("featured", false); items.add(p); }
        }
        for (Object o : hydrated) {
            @SuppressWarnings("unchecked")
            Map<String, Object> mrow = json.convertValue(o, LinkedHashMap.class);
            Object id = mrow.get("id");
            if (pinned != null && pinned.toString().equals(String.valueOf(id))) {
                if (firstPage) continue;                      // already first
                mrow.put("pinned", true);
            } else mrow.put("pinned", false);
            mrow.put("featured", featured != null && featured.toString().equals(String.valueOf(id)) && (pinned == null || !firstPage));
            items.add(mrow);
        }
        long count = counterOf(reelId, "comment");
        boolean enabled = ReelItemEnricher.commentsAllowed(m, viewer != null && viewer.equals(author),
                c.ext() != null && c.ext().viewer() != null && c.ext().viewer().following());
        return new CommentsPage(items, next, pinned, enabled, count);
    }

    public Map<String, Object> addComment(UUID viewer, UUID reelId, CommentRequest req, String idemKey) {
        @SuppressWarnings("unchecked")
        Map<String, Object> out = idempotent(viewer, "comment:" + reelId, idemKey, Map.class, () -> doAddComment(viewer, reelId, req));
        return out;
    }

    private Map<String, Object> doAddComment(UUID viewer, UUID reelId, CommentRequest req) {
        ReelCard c = visible(viewer, reelId);
        UUID author = c.creator() == null ? null : c.creator().id();
        ReelMetaStore.Meta m = meta.one(reelId).orElse(ReelMetaStore.Meta.defaults(reelId, author));
        boolean following = c.ext() != null && c.ext().viewer() != null && c.ext().viewer().following();
        if (!ReelItemEnricher.commentsAllowed(m, viewer.equals(author), following)) {
            throw new ReelViewerException(HttpStatus.FORBIDDEN, "COMMENTS_OFF", "Comments are turned off for this reel.");
        }
        String text = req == null || req.text() == null ? "" : req.text().strip();
        if (text.isEmpty()) throw new ReelViewerException(HttpStatus.BAD_REQUEST, "COMMENT_EMPTY", "Write something first.");
        if (DisplayNames.graphemeCount(text) > props.getComments().getMaxLength()) {
            throw new ReelViewerException(HttpStatus.BAD_REQUEST, "COMMENT_TOO_LONG",
                    "Comments can be at most " + props.getComments().getMaxLength() + " characters.");
        }
        if (!viewer.equals(author) && restricted(text, m.restrictedWords())) {
            throw new ReelViewerException(HttpStatus.UNPROCESSABLE_ENTITY, "COMMENT_RESTRICTED",
                    "This comment can't be posted on this reel.");
        }
        rateLimiter.checkComment(viewer);
        Object created = req.replyTo() == null
                ? hydrator.hydrate(comments.createComment(reelId, viewer, text, null, null))
                : hydrator.hydrate(comments.replyTo(req.replyTo(), viewer, text, null));
        @SuppressWarnings("unchecked")
        Map<String, Object> out = json.convertValue(created, LinkedHashMap.class);
        out.put("pinned", false);
        out.put("featured", false);
        return out;
    }

    public void editComment(UUID viewer, UUID reelId, UUID commentId, CommentEdit req) {
        CommentLookupEntity look = commentLookup.findById(commentId).orElseThrow(() ->
                new ReelViewerException(HttpStatus.NOT_FOUND, "COMMENT_NOT_FOUND", "This comment isn't available."));
        if (!reelId.equals(look.getPostId())) throw new ReelViewerException(HttpStatus.NOT_FOUND, "COMMENT_NOT_FOUND", "This comment isn't available.");
        if (!viewer.equals(look.getAuthorId())) throw new ReelViewerException(HttpStatus.FORBIDDEN, "NOT_COMMENT_AUTHOR", "Only the author can edit this comment.");
        Instant created = look.getCreatedAt();
        if (created != null && created.plus(Duration.ofMinutes(props.getComments().getEditWindowMinutes())).isBefore(Instant.now())) {
            throw new ReelViewerException(HttpStatus.CONFLICT, "EDIT_WINDOW_CLOSED", "This comment can no longer be edited.");
        }
        String text = req == null || req.text() == null ? "" : req.text().strip();
        if (text.isEmpty()) throw new ReelViewerException(HttpStatus.BAD_REQUEST, "COMMENT_EMPTY", "Write something first.");
        if (DisplayNames.graphemeCount(text) > props.getComments().getMaxLength()) {
            throw new ReelViewerException(HttpStatus.BAD_REQUEST, "COMMENT_TOO_LONG", "That comment is too long.");
        }
        // Same creator filter as addComment: an edit must not slip a restricted word past it.
        UUID creator = creatorOf(reelId);
        List<String> words = meta.one(reelId).map(ReelMetaStore.Meta::restrictedWords).orElse(List.of());
        if (!viewer.equals(creator) && restricted(text, words)) {
            throw new ReelViewerException(HttpStatus.UNPROCESSABLE_ENTITY, "COMMENT_RESTRICTED",
                    "This comment can't be posted on this reel.");
        }
        comments.editComment(commentId, viewer, text);
    }

    /** The comment's author, or the reel's creator (creator tools), may delete it. */
    public void deleteComment(UUID viewer, UUID reelId, UUID commentId) {
        CommentLookupEntity look = commentLookup.findById(commentId).orElse(null);
        if (look == null || !reelId.equals(look.getPostId())) return;            // idempotent
        UUID creator = creatorOf(reelId);
        boolean mine = viewer.equals(look.getAuthorId());
        if (!mine && !viewer.equals(creator)) throw new ReelViewerException(HttpStatus.FORBIDDEN, "NOT_COMMENT_AUTHOR", "You can't delete this comment.");
        comments.deleteComment(commentId, look.getAuthorId());
        meta.one(reelId).filter(m -> commentId.equals(m.pinnedCommentId())).ifPresent(m -> meta.setPinnedComment(reelId, m.authorId(), null));
    }

    public void pinComment(UUID viewer, UUID reelId, UUID commentId, boolean pin) {
        UUID creator = requireOwner(viewer, reelId);
        if (pin) {
            CommentLookupEntity look = commentLookup.findById(commentId).orElse(null);
            if (look == null || !reelId.equals(look.getPostId()) || Boolean.TRUE.equals(look.getReply())) {
                throw new ReelViewerException(HttpStatus.NOT_FOUND, "COMMENT_NOT_FOUND", "Only a comment on this reel can be pinned.");
            }
            meta.setPinnedComment(reelId, creator, commentId);
        } else {
            meta.one(reelId).filter(m -> commentId.equals(m.pinnedCommentId())).ifPresent(m -> meta.setPinnedComment(reelId, creator, null));
        }
    }

    // ═════════════════════════════════════════════════════════════════════════
    //  Creator tools
    // ═════════════════════════════════════════════════════════════════════════

    public ReelCard patch(UUID viewer, UUID reelId, ReelPatch req) {
        return patch(viewer, reelId, req, null);
    }

    /**
     * Edit a reel. The caption and the cover go through the SAME service as a post edit (docs/post-actions/): moderation again,
     * a version that moves ({@code expectedVersion} = the {@code If-Match} header: a different one is 409), an audit row, a
     * POST_UPDATED event, and a cover that must be a picture the author owns. A reel that moderators hold or removed cannot be
     * edited by its creator at all. 30 edits a minute per account (shared with post edits).
     */
    public ReelCard patch(UUID viewer, UUID reelId, ReelPatch req, Long expectedVersion) {
        UUID creator = requireOwner(viewer, reelId);
        rateLimiter.check("post-edit", viewer, 30, Duration.ofMinutes(1));
        PostByIdEntity live = postService.getById(reelId);
        if (live != null) ak.dev.nibras.app.common.security.ContentAccessPolicy.requireNotLockedByModeration(live.getStatus());
        if (req == null) return get(viewer, reelId);
        String cover = req.coverUrl() == null ? null : req.coverUrl().strip();
        boolean coverGiven = cover != null && !cover.isEmpty();
        if (req.caption() != null || coverGiven) {
            postService.editPost(reelId, viewer, new CassandraPostService.EditPostCommand(req.caption(), null, null, null, null, null,
                    null, null, null, coverGiven ? cover : null, expectedVersion));
            meta.markEdited(reelId, creator, Instant.now());     // publishedAt is never touched (spec §4.1)
        }
        String policy = null;
        Boolean share = null, remix = null, download = null;
        if (req.permissions() != null) {
            if (req.permissions().comments() != null) {
                policy = req.permissions().comments().trim().toUpperCase(Locale.ROOT);
                if (!Set.of("EVERYONE", "FOLLOWERS", "OFF").contains(policy)) {
                    throw new ReelViewerException(HttpStatus.BAD_REQUEST, "PERMISSION_INVALID", "Comments must be EVERYONE, FOLLOWERS or OFF.");
                }
            }
            share = req.permissions().share();
            remix = req.permissions().remix();               // v2 extras: real creator permissions (default OFF)
            download = req.permissions().download();
        }
        List<String> words = null;
        if (req.restrictedWords() != null) {
            words = req.restrictedWords().stream().filter(Objects::nonNull).map(String::strip).filter(w -> !w.isEmpty())
                    .map(w -> w.length() > 64 ? w.substring(0, 64) : w).distinct()
                    .limit(props.getComments().getMaxRestrictedWords()).toList();
        }
        boolean settingsChanged = policy != null || share != null || remix != null || download != null || words != null
                || req.hideLikeCounts() != null;
        if (settingsChanged) {
            meta.updateSettings(reelId, creator, null, req.hideLikeCounts(), policy, share, remix, download, words);   // the cover was handled by the edit above
            if (Boolean.FALSE.equals(download)) safe(() -> downloadRevoked(reelId));
        }
        return get(viewer, reelId);
    }

    public void pin(UUID viewer, UUID reelId, boolean on) {
        UUID creator = requireOwner(viewer, reelId);
        if (on) {
            boolean already = meta.one(reelId).map(m -> m.pinnedAt() != null).orElse(false);
            if (!already && livePinnedCount(creator) >= props.getLimits().getMaxPinned()) {
                throw new ReelViewerException(HttpStatus.CONFLICT, "PIN_LIMIT",
                        "You can pin up to " + props.getLimits().getMaxPinned() + " reels.");
            }
        }
        meta.setPinned(reelId, creator, on);
    }

    /**
     * Pins that count toward the limit. {@code pinnedOf} already skips archived reels; a reel deleted through the posts
     * endpoint keeps its reel_meta row (and pin), and its owner can no longer unpin it ({@link #creatorOf} answers
     * unavailable), so its pin must not hold a slot either.
     */
    private int livePinnedCount(UUID creator) {
        int n = 0;
        for (UUID id : meta.pinnedOf(creator)) {
            PostByIdEntity p = postService.getById(id);
            if (p != null && !CassandraPostService.DELETED.equals(p.getStatus())) n++;
        }
        return n;
    }

    public void archive(UUID viewer, UUID reelId, boolean on) {
        UUID creator = requireOwner(viewer, reelId);
        meta.setArchived(reelId, creator, on);
    }

    /**
     * Delete a reel: the same soft delete as any post (docs/post-actions/): it disappears from feeds, search, tags and the reels list at
     * once, lives 30 days in Recently deleted and is restored whole (its viewer rows, translations and settings are kept until the
     * purge). Idempotent: deleting a reel that is already deleted is a success again. A reel that moderators hold or removed is not the
     * creator's to delete (403).
     */
    public void delete(UUID viewer, UUID reelId) {
        if (viewer == null) throw new ReelViewerException(HttpStatus.UNAUTHORIZED, "AUTH_REQUIRED", "Sign in to continue.");
        rateLimiter.check("post-delete", viewer, 30, Duration.ofMinutes(1));
        PostByIdEntity p = postService.getById(reelId);
        if (p == null || !"REEL".equalsIgnoreCase(p.getPostType())) throw ReelViewerException.unavailable();
        if (!viewer.equals(p.getAuthorId())) throw ReelViewerException.notOwner();
        postService.deletePost(reelId, viewer);
        safe(() -> downloadRevoked(reelId));                  // watermarked copies stop being served while it is deleted
    }

    public Insights insights(UUID viewer, UUID reelId) {
        requireOwner(viewer, reelId);
        MapSqlParameterSource p = new MapSqlParameterSource("r", reelId);
        Map<String, Object> agg = jdbc.queryForMap("""
                SELECT COUNT(*) AS views,
                       COUNT(*) FILTER (WHERE qualified) AS qualified,
                       COALESCE(SUM(watch_ms), 0) AS watch_ms,
                       COALESCE(AVG(LEAST(1.0, watch_ms::float8 / NULLIF(duration_ms, 0))), 0) AS ratio,
                       COALESCE(AVG(CASE WHEN completed THEN 1.0 ELSE 0.0 END), 0) AS completion
                  FROM reel_views WHERE reel_id = :r
                """, p);
        List<RetentionBucket> buckets = new ArrayList<>();
        Map<Integer, Long> byBucket = new HashMap<>();
        jdbc.query("""
                SELECT LEAST(9, FLOOR(LEAST(1.0, watch_ms::float8 / NULLIF(duration_ms, 0)) * 10))::int AS b, COUNT(*) AS n
                  FROM reel_views WHERE reel_id = :r AND duration_ms > 0 GROUP BY 1
                """, p, rs -> { byBucket.put(rs.getInt("b"), rs.getLong("n")); });
        // "still watching at x%": viewers whose watch fraction reached the bucket's lower bound
        long cumulative = 0;
        long[] reach = new long[10];
        for (int b = 9; b >= 0; b--) { cumulative += byBucket.getOrDefault(b, 0L); reach[b] = cumulative; }
        for (int b = 0; b < 10; b++) buckets.add(new RetentionBucket(b * 10, b * 10 + 10, reach[b]));
        long follows = 0;
        try {
            Long f = jdbc.queryForObject("SELECT COALESCE(follows, 0) FROM reel_test_pools WHERE reel_id = :r", p, Long.class);
            follows = f == null ? 0 : f;
        } catch (Exception ignored) { /* no pool row yet */ }
        Instant published = meta.one(reelId).map(ReelMetaStore.Meta::publishedAt).orElse(null);
        return new Insights(reelId, num(agg.get("views")), num(agg.get("qualified")), num(agg.get("watch_ms")),
                dbl(agg.get("ratio")), dbl(agg.get("completion")), likeCount(reelId), counterOf(reelId, "comment"),
                counterOf(reelId, "share"), counterOf(reelId, "save"),
                meta.repostCounts(List.of(reelId)).getOrDefault(reelId, 0L), follows, buckets, published);
    }

    // ═════════════════════════════════════════════════════════════════════════
    //  v2 extras: share to story, creator defaults
    // ═════════════════════════════════════════════════════════════════════════

    /**
     * Shares the reel to the viewer's own story as a poster card whose text carries the reel link (clients render a
     * {@code /reels/{id}} link in a story as a "Watch reel" card). A story is seen by the sharer's audience, which may
     * not be allowed to see the reel: so only a publicly shareable reel may be put on someone else's story; the
     * creator may share their own non-public reel with the reel's own audience.
     */
    UUID shareToStory(UUID viewer, UUID reelId, ShareRequest req, String link) {
        var ss = stories == null ? null : stories.getIfAvailable();
        if (ss == null) throw new ReelViewerException(HttpStatus.SERVICE_UNAVAILABLE, "STORY_UNAVAILABLE", "Stories aren't available right now.");
        PostByIdEntity post = postService.getById(reelId);
        if (post == null) throw ReelViewerException.unavailable();
        boolean own = viewer.equals(post.getAuthorId());
        ReelSharePageController page = sharePage == null ? null : sharePage.getIfAvailable();
        boolean isPublic = page != null && page.publicPreview(reelId) != null;
        if (!isPublic && !own) {
            throw new ReelViewerException(HttpStatus.FORBIDDEN, "SHARE_STORY_NOT_PUBLIC",
                    "Only public reels can be added to your story.");
        }
        String visibility = isPublic ? "PUBLIC" : (post.getVisibility() == null ? "FOLLOWERS_ONLY" : post.getVisibility());
        String poster = meta.one(reelId).map(ReelMetaStore.Meta::coverUrl).orElse(null);
        if (poster == null) poster = post.getThumbnailUrl();
        String note = req == null || req.note() == null ? "" : req.note().strip();
        if (note.length() > 500) note = note.substring(0, 500);
        String text = note.isEmpty() ? link : note + "\n" + link;
        var story = ss.createStory(viewer, poster == null ? "TEXT" : "PHOTO", visibility, poster, poster, text);
        return story == null ? null : story.getStoryId();
    }

    /** Creator defaults for reels created from now on (download / remix, both OFF until switched on). */
    public ReelMetaStore.CreatorSettings creatorSettings(UUID viewer) {
        if (viewer == null) throw new ReelViewerException(HttpStatus.UNAUTHORIZED, "AUTH_REQUIRED", "Sign in to continue.");
        return meta.creatorSettings(viewer);
    }

    public ReelMetaStore.CreatorSettings saveCreatorSettings(UUID viewer, Boolean allowDownload, Boolean allowRemix) {
        if (viewer == null) throw new ReelViewerException(HttpStatus.UNAUTHORIZED, "AUTH_REQUIRED", "Sign in to continue.");
        return meta.saveCreatorSettings(viewer, allowDownload, allowRemix);
    }

    /** Hook for the download service: revoking the permission invalidates cached copies. */
    private java.util.function.Consumer<UUID> onDownloadRevoked;

    public void onDownloadRevoked(java.util.function.Consumer<UUID> hook) { this.onDownloadRevoked = hook; }

    private void downloadRevoked(UUID reelId) {
        if (onDownloadRevoked != null) onDownloadRevoked.accept(reelId);
    }

    // ═════════════════════════════════════════════════════════════════════════
    //  Helpers
    // ═════════════════════════════════════════════════════════════════════════

    /** Copy link without counting a share: visible-first, then the three forms of the same reel link. */
    public LinkResult linkInfo(UUID viewer, UUID reelId) {
        visible(viewer, reelId);
        String web = props.getWebAppUrl() == null ? "" : props.getWebAppUrl().replaceAll("/+$", "");
        String scheme = props.getAppScheme() == null || props.getAppScheme().isBlank() ? "nibras" : props.getAppScheme();
        return new LinkResult(link(reelId), web + "/reels/" + reelId, scheme + "://reels/" + reelId);
    }

    public String link(UUID reelId) {
        String base = props.getPublicBaseUrl() == null ? "" : props.getPublicBaseUrl().replaceAll("/+$", "");
        return base + "/reels/" + reelId;
    }

    private ReelCard visible(UUID viewer, UUID reelId) {
        if (viewer == null) throw new ReelViewerException(HttpStatus.UNAUTHORIZED, "AUTH_REQUIRED", "Sign in to continue.");
        return get(viewer, reelId);
    }

    private UUID creatorOf(UUID reelId) {
        PostByIdEntity p = postService.getById(reelId);
        if (p == null || CassandraPostService.DELETED.equals(p.getStatus()) || !"REEL".equalsIgnoreCase(p.getPostType())) {
            throw ReelViewerException.unavailable();
        }
        return p.getAuthorId();
    }

    private UUID requireOwner(UUID viewer, UUID reelId) {
        if (viewer == null) throw new ReelViewerException(HttpStatus.UNAUTHORIZED, "AUTH_REQUIRED", "Sign in to continue.");
        UUID creator = creatorOf(reelId);
        if (!viewer.equals(creator)) throw ReelViewerException.notOwner();
        return creator;
    }

    private void limitAction(UUID viewer) {
        rateLimiter.check("reel-action", viewer, props.getLimits().getActionsPerMinute(), Duration.ofMinutes(1));
    }

    private long likeCount(UUID reelId) { return counterOf(reelId, "reaction"); }

    private long counterOf(UUID reelId, String which) {
        try {
            return counters.findByPostId(reelId).map(c -> {
                Long v = switch (which) {
                    case "reaction" -> c.getReactionCount();
                    case "comment" -> c.getCommentCount();
                    case "share" -> c.getShareCount();
                    case "save" -> c.getSaveCount();
                    default -> 0L;
                };
                return v == null ? 0L : Math.max(0L, v);
            }).orElse(0L);
        } catch (Exception e) {
            return 0L;
        }
    }

    private Map<String, Object> pinnedRow(UUID commentId, UUID reelId) {
        try {
            CommentLookupEntity look = commentLookup.findById(commentId).orElse(null);
            if (look == null || !reelId.equals(look.getPostId())) return null;
            CommentByPostEntity row = commentRows.findRow(reelId, look.getCreatedAt(), commentId).orElse(null);
            if (row == null) return null;
            List<?> h = hydrator.hydrateComments(List.of(row));
            if (h.isEmpty()) return null;
            @SuppressWarnings("unchecked")
            Map<String, Object> m = json.convertValue(h.get(0), LinkedHashMap.class);
            return m;
        } catch (Exception e) {
            return null;
        }
    }

    /** Whole-word, case-insensitive, normalized match against the creator's restricted words. */
    static boolean restricted(String text, List<String> words) {
        if (words == null || words.isEmpty() || text == null) return false;
        String loose = ak.dev.nibras.app.search.text.TextNormalizer.loose(text);
        Set<String> tokens = new HashSet<>(ak.dev.nibras.app.search.text.TextNormalizer.strictTokens(loose));
        String joined = " " + String.join(" ", ak.dev.nibras.app.search.text.TextNormalizer.strictTokens(loose)) + " ";
        for (String w : words) {
            String lw = ak.dev.nibras.app.search.text.TextNormalizer.loose(w);
            if (lw == null || lw.isBlank()) continue;
            List<String> wt = ak.dev.nibras.app.search.text.TextNormalizer.strictTokens(lw);
            if (wt.isEmpty()) continue;
            if (wt.size() == 1 ? tokens.contains(wt.get(0)) : joined.contains(" " + String.join(" ", wt) + " ")) return true;
        }
        return false;
    }

    private <T> T idempotent(UUID viewer, String scope, String key, Class<T> type, Supplier<T> action) {
        if (key == null || key.isBlank() || key.length() > 128) return action.get();
        String k = "reels:idem:" + viewer + ":" + scope + ":" + key.strip();
        try {
            String prior = redis.opsForValue().get(k);
            if (prior != null) return json.readValue(prior, type);
        } catch (Exception e) { log.debug("[REELS-VIEWER] idempotency read failed: {}", e.getMessage()); }
        T result = action.get();
        try {
            redis.opsForValue().set(k, json.writeValueAsString(result), Duration.ofHours(props.getLimits().getIdempotencyHours()));
        } catch (Exception e) { log.debug("[REELS-VIEWER] idempotency write failed: {}", e.getMessage()); }
        return result;
    }

    private static String nonce(UUID viewer, UUID reelId, UUID conv) {
        return "reel-share-" + UUID.nameUUIDFromBytes((viewer + ":" + reelId + ":" + conv + ":" + (System.currentTimeMillis() / 60_000)).getBytes());
    }

    private static Instant parseInstant(String raw) {
        try { return Instant.parse(raw.trim()); } catch (Exception e) {
            throw new ReelViewerException(HttpStatus.BAD_REQUEST, "CURSOR_INVALID", "Invalid cursor.");
        }
    }

    private static long num(Object o) { return o instanceof Number n ? n.longValue() : 0L; }
    private static double dbl(Object o) { return o instanceof Number n ? Math.round(n.doubleValue() * 10_000.0) / 10_000.0 : 0.0; }

    private static void safe(Runnable r) {
        try { r.run(); } catch (Exception e) { log.debug("[REELS-VIEWER] side effect skipped: {}", e.getMessage()); }
    }
}
