package ak.dev.nibras.app.feed;

import ak.dev.nibras.app.common.exception.BadRequestException;
import ak.dev.nibras.app.common.exception.ResourceNotFoundException;
import ak.dev.nibras.app.feed.api.FeedDtos.*;
import ak.dev.nibras.app.feed.config.FeedProperties;
import ak.dev.nibras.app.feed.core.*;
import ak.dev.nibras.app.feed.core.SocialModels.*;
import ak.dev.nibras.app.feed.ranking.FeedSessionService;
import ak.dev.nibras.app.feed.social.EligibilityService;
import ak.dev.nibras.app.feed.social.EligibilityService.PostFacts;
import ak.dev.nibras.app.feed.social.EligibilityService.ViewerFilter;
import ak.dev.nibras.app.feed.social.FeedSignals;
import ak.dev.nibras.app.feed.social.RelationshipService;
import ak.dev.nibras.app.feed.social.RelationshipService.Graph;
import ak.dev.nibras.app.feed.social.SocialContextService;
import ak.dev.nibras.app.feed.social.SocialContextService.PostRef;
import ak.dev.nibras.app.feed.store.*;
import ak.dev.nibras.app.feed.store.FeedPreferenceStore.Feedback;
import ak.dev.nibras.app.feed.store.ProfileLookup.Profile;
import ak.dev.nibras.app.feed.store.SocialActivityStore.ActivityRow;
import ak.dev.nibras.app.post.cassandra.entity.PostByIdEntity;
import ak.dev.nibras.app.post.cassandra.repository.PostByIdRepository;
import ak.dev.nibras.app.post.cassandra.service.AuthorAffinityService;
import ak.dev.nibras.app.post.cassandra.service.CassandraReactionService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.*;

/**
 * Everything a viewer DOES to their feed and everything they may ask it about: qualified impressions, explicit
 * feedback (Hide / Not Interested / Show fewer / More like this), muting a friend's activity, activity-sharing
 * settings, the reaction picker, the reactors list and "Why am I seeing this?". The server resolves author and
 * topic itself — the client only names the post (§24.3: never trust client-supplied ranking inputs).
 */
@Slf4j
@Service
public class FeedActions {

    private static final Set<String> KINDS = Set.of("HIDE", "NOT_INTERESTED", "SHOW_FEWER", "MORE_LIKE_THIS", "REPORT");
    private static final Set<String> SCOPES = Set.of("POST", "AUTHOR", "TOPIC");
    private static final Set<String> REASONS = Set.of("NOT_INTERESTED_TOPIC", "NOT_INTERESTED_AUTHOR", "SEEN_TOO_OFTEN", "OTHER");

    private final FeedProperties props;
    private final FeedLogStore logStore;
    private final FeedSessionService sessions;
    private final FeedPreferenceStore prefs;
    private final TopicScoreStore topicScores;
    private final AuthorAffinityService affinity;
    private final PostByIdRepository posts;
    private final EligibilityService eligibility;
    private final RelationshipService relationships;
    private final SocialContextService socialContext;
    private final SocialActivityStore activityStore;
    private final ReactionTypeStore reactionTypes;
    private final CassandraReactionService reactions;
    private final FeedSignals signals;
    private final ProfileLookup profiles;
    /** Resolves POST / RESEARCH / QUESTION items for feedback and "Why am I seeing this?". */
    private final FeedTargets targets;

    public FeedActions(FeedProperties props, FeedLogStore logStore, FeedSessionService sessions, FeedPreferenceStore prefs,
                       TopicScoreStore topicScores, AuthorAffinityService affinity, PostByIdRepository posts,
                       EligibilityService eligibility, RelationshipService relationships, SocialContextService socialContext,
                       SocialActivityStore activityStore, ReactionTypeStore reactionTypes,
                       CassandraReactionService reactions, FeedSignals signals, ProfileLookup profiles, FeedTargets targets) {
        this.props = props; this.logStore = logStore; this.sessions = sessions; this.prefs = prefs;
        this.topicScores = topicScores; this.affinity = affinity; this.posts = posts; this.eligibility = eligibility;
        this.relationships = relationships; this.socialContext = socialContext; this.activityStore = activityStore;
        this.reactionTypes = reactionTypes; this.reactions = reactions; this.signals = signals; this.profiles = profiles;
        this.targets = targets;
    }

    // ═════════════════════════════════════════════════════════════════════════
    //  impressions (§7 signal quality)
    // ═════════════════════════════════════════════════════════════════════════

    /**
     * Records feed impressions. An impression is QUALIFIED when at least 50% of the card was visible for at least 1 s,
     * or media played for at least 2 s (§7). The flag is computed here from the raw numbers — the client's word is not
     * taken. Event ids make the call idempotent: a retried batch counts once.
     *
     * @return accepted / duplicate / qualified counts
     */
    public Map<String, Integer> recordImpressions(UUID viewer, ImpressionBatch batch) {
        FeedProperties.Session s = props.getSession();
        int accepted = 0, duplicates = 0, qualifiedCount = 0;
        if (batch == null || batch.events() == null) return Map.of("accepted", 0, "duplicates", 0, "qualified", 0);
        List<FeedLogStore.Impression> rows = new ArrayList<>();
        Set<String> inBatch = new HashSet<>();
        for (ImpressionEvent e : batch.events().subList(0, Math.min(100, batch.events().size()))) {
            UUID postId = uuid(e.postId());
            if (postId == null || e.eventId() == null || e.eventId().isBlank() || e.eventId().length() > 64) continue;
            if (!inBatch.add(e.eventId())) { duplicates++; continue; }
            int ms = clamp(e.visibleMs(), 0, 3_600_000), pct = clamp(e.visiblePct(), 0, 100), play = clamp(e.playMs(), 0, 3_600_000);
            boolean qualified = (pct >= s.getQualifiedVisiblePct() && ms >= s.getQualifiedVisibleMs()) || play >= s.getQualifiedPlayMs();
            rows.add(new FeedLogStore.Impression(e.eventId(), viewer, postId, batch.requestId(), batch.surface(),
                    e.position() == null ? 0 : e.position(), ms, pct, qualified, Instant.now()));
        }
        boolean[] isNew = logStore.addImpressions(rows);       // one round trip for the whole batch
        for (int i = 0; i < rows.size(); i++) {
            FeedLogStore.Impression r = rows.get(i);
            if (!isNew[i]) { duplicates++; continue; }
            accepted++;
            if (r.qualified()) {
                qualifiedCount++;
                sessions.markSeen(viewer, r.postId(), Instant.now());
                sessions.countQualifiedImpression(r.postId());
            }
        }
        return Map.of("accepted", accepted, "duplicates", duplicates, "qualified", qualifiedCount);
    }

    // ═════════════════════════════════════════════════════════════════════════
    //  explicit feedback (§4.4, §7, §9)
    // ═════════════════════════════════════════════════════════════════════════

    public Map<String, Object> feedback(UUID viewer, FeedbackRequest req) {
        if (req == null) throw new BadRequestException("A body is required.", "FEEDBACK_INVALID");
        UUID postId = uuid(req.postId());
        String kind = req.kind() == null ? "" : req.kind().trim().toUpperCase();
        String scope = req.scope() == null || req.scope().isBlank() ? "POST" : req.scope().trim().toUpperCase();
        if (postId == null) throw new BadRequestException("postId is required.", "FEEDBACK_INVALID");
        if (!KINDS.contains(kind)) throw new BadRequestException("Unknown feedback kind.", "FEEDBACK_KIND_INVALID");
        if (!SCOPES.contains(scope)) throw new BadRequestException("Unknown feedback scope.", "FEEDBACK_SCOPE_INVALID");
        String reason = req.reason() != null && REASONS.contains(req.reason().toUpperCase()) ? req.reason().toUpperCase() : null;

        // POST (unchanged), RESEARCH or QUESTION — the feed ranks all three; an omitted contentType is detected from the id.
        FeedTargets.Target target = targets.require(postId, FeedTargets.parse(req.contentType()));
        UUID author = target.authorId();
        Integer topic = target.topicId();
        if ("AUTHOR".equals(scope) && (author == null || author.equals(viewer))) throw new BadRequestException("Cannot apply to yourself.", "FEEDBACK_SCOPE_INVALID");
        if ("TOPIC".equals(scope) && topic == null) throw new BadRequestException(
                target.type() == FeedTargets.Type.POST ? "This post has no topic." : "This item has no topic.", "FEEDBACK_SCOPE_INVALID");

        // scope POST = "this item" for every type; the id is stored in post_id (research / question ids share the id space)
        UUID id = prefs.addFeedback(new Feedback(null, viewer, postId, "POST".equals(scope) ? null : author,
                "TOPIC".equals(scope) ? topic : null, kind, scope, reason, req.surface(), Instant.now()));
        if (target.type() != FeedTargets.Type.POST) prefs.setContentType(id, target.type().name());

        // learning: the strength of the signal follows what the person chose (§9)
        applyLearning(viewer, kind, scope, author, topic, +1);
        return Map.of("feedbackId", id.toString(), "kind", kind, "scope", scope, "undoable", true, "contentType", target.type().name());
    }

    /** The card's "Undo": removes the feedback AND reverses what it taught. */
    public boolean undoFeedback(UUID viewer, UUID feedbackId) {
        Optional<Feedback> f = prefs.activeFeedback(viewer, 90).stream().filter(x -> feedbackId.equals(x.id())).findFirst();
        if (f.isEmpty()) return false;
        if (!prefs.undoFeedback(viewer, feedbackId)) return false;
        Feedback x = f.get();
        applyLearning(viewer, x.kind(), x.scope(), x.authorId(), x.topicId(), -1);
        return true;
    }

    private void applyLearning(UUID viewer, String kind, String scope, UUID author, Integer topic, int sign) {
        double longD = 0, shortD = 0; long aff = 0;
        switch (kind) {
            case "HIDE" -> { longD = -1.5; shortD = -2.0; aff = -3; }
            case "NOT_INTERESTED" -> { longD = "TOPIC".equals(scope) ? -4.0 : -2.5; shortD = -3.0; aff = "AUTHOR".equals(scope) ? -6 : -3; }
            case "SHOW_FEWER" -> { longD = -1.5; shortD = -1.5; aff = -2; }
            case "MORE_LIKE_THIS" -> { longD = 2.0; shortD = 2.0; aff = 3; }
            default -> { return; }      // REPORT: moderation's business, not a topic preference
        }
        try {
            if (topic != null && !"AUTHOR".equals(scope)) topicScores.bump(viewer, topic, sign * longD, sign * shortD);
            else if (topic != null) topicScores.bump(viewer, topic, sign * longD * 0.4, sign * shortD * 0.4);
            if (author != null && !"TOPIC".equals(scope)) affinity.record(viewer, author, sign * aff);
        } catch (Exception e) { log.debug("[FEEDBACK] learning skipped: {}", e.getMessage()); }
    }

    // ── mute friend activity ─────────────────────────────────────────────────

    public void muteFriendActivity(UUID viewer, UUID actor) {
        if (actor == null || actor.equals(viewer)) throw new BadRequestException("Invalid person.", "MUTE_INVALID");
        prefs.muteActor(viewer, actor);
        relationships.invalidate(viewer);
    }

    public void unmuteFriendActivity(UUID viewer, UUID actor) { prefs.unmuteActor(viewer, actor); }

    public List<ActorDto> mutedFriendActivity(UUID viewer) {
        Set<UUID> ids = prefs.mutedActors(viewer);
        Map<UUID, Profile> p = profiles.bulk(ids);
        List<ActorDto> out = new ArrayList<>();
        for (UUID id : ids) {
            Profile pr = p.get(id);
            out.add(new ActorDto(id.toString(), pr == null ? null : pr.displayName(), pr == null ? null : pr.avatarUrl(), null));
        }
        return out;
    }

    // ═════════════════════════════════════════════════════════════════════════
    //  activity sharing settings (§3.4)
    // ═════════════════════════════════════════════════════════════════════════

    public ActivitySharingDto activitySharing(UUID user) { return toDto(prefs.settingsOf(user)); }

    public ActivitySharingDto updateActivitySharing(UUID user, ActivitySharingDto in) {
        ActivitySettings cur = prefs.settingsOf(user);
        ShareWith w = in.shareActivityWith() == null ? cur.shareWith() : parseStrict(in.shareActivityWith());
        ActivitySettings next = new ActivitySettings(w,
                in.shareLikes() == null ? cur.shareLikes() : in.shareLikes(),
                in.shareComments() == null ? cur.shareComments() : in.shareComments(),
                in.shareShares() == null ? cur.shareShares() : in.shareShares());
        prefs.saveSettings(user, next);
        // retroactive: viewers see the change on their next page, because context is re-checked at delivery (§3.4)
        return toDto(next);
    }

    private static ShareWith parseStrict(String s) {
        try { return ShareWith.valueOf(s.trim().toUpperCase()); }
        catch (Exception e) { throw new BadRequestException("shareActivityWith must be EVERYONE, FOLLOWERS, MUTUALS or NOBODY.", "ACTIVITY_SHARING_INVALID"); }
    }

    private static ActivitySharingDto toDto(ActivitySettings s) {
        return new ActivitySharingDto(s.shareWith().name(), s.shareLikes(), s.shareComments(), s.shareShares());
    }

    // ═════════════════════════════════════════════════════════════════════════
    //  reactions (§4.3) — idempotent
    // ═════════════════════════════════════════════════════════════════════════

    /** Idempotent: the same request twice records one like (acceptance #25). */
    public Map<String, Object> like(UUID viewer, UUID postId) { return react(viewer, postId, FeedReactionType.LIKE); }

    public Map<String, Object> unlike(UUID viewer, UUID postId) {
        reactions.removePostReaction(postId, viewer);
        reactionTypes.clear(postId, viewer);
        return Map.of("reacted", false, "reaction", "");
    }

    /** Set or change the viewer's reaction. The like (and its counter) exists exactly once whatever type is chosen. */
    public Map<String, Object> react(UUID viewer, UUID postId, FeedReactionType type) {
        if (type == null) throw new BadRequestException("Unknown reaction type.", "REACTION_TYPE_INVALID");
        PostByIdEntity post = posts.findById(postId).orElseThrow(() -> new ResourceNotFoundException("Post not found."));
        requireVisible(viewer, post);
        reactions.addPostReaction(postId, viewer);          // no-op when the like already exists
        reactionTypes.set(postId, viewer, type.name());
        if (type != FeedReactionType.LIKE) signals.reacted(viewer, postId, type.name());
        return Map.of("reacted", true, "reaction", type.name());
    }

    // ═════════════════════════════════════════════════════════════════════════
    //  people who reacted (§4.1 #4, §4.4)
    // ═════════════════════════════════════════════════════════════════════════

    /**
     * Reactors the CALLER is allowed to see. A person appears only if they are not blocked, muted or inactive, AND their
     * own activity-sharing setting lets this viewer see it — so the list never reveals more than the social bar would.
     * Strangers whose setting is EVERYONE are listed after the people the viewer knows.
     */
    public ReactorsPage reactors(UUID viewer, UUID postId, int limit) {
        PostByIdEntity post = posts.findById(postId).orElseThrow(() -> new ResourceNotFoundException("Post not found."));
        requireVisible(viewer, post);
        Graph g = relationships.graphOf(viewer);
        ViewerFilter f = eligibility.filterFor(viewer);

        List<ActivityRow> rows = activityStore.reactorsOf(postId, 300);
        Set<UUID> ids = new LinkedHashSet<>();
        rows.forEach(r -> { if (!r.actorId().equals(viewer)) ids.add(r.actorId()); });
        Map<UUID, Actor> rel = relationships.resolve(g, ids);
        Map<UUID, ActivitySettings> settings = prefs.bulkSettings(ids);
        Map<UUID, Profile> prof = profiles.bulk(ids);
        Map<UUID, String> types = reactionTypes.typesOfPost(postId);

        List<ReactorDto> known = new ArrayList<>(), strangers = new ArrayList<>();
        for (UUID id : ids) {
            Profile p = prof.get(id);
            if (p == null || !p.active() || f.blocked().contains(id) || f.muted().contains(id)) continue;
            ActivitySettings s = settings.getOrDefault(id, ActivitySettings.DEFAULT);
            Actor a = rel.get(id);
            boolean allowed = a != null ? ActivityVisibility.allows(s, a, ActionType.LIKE)
                    : (s.shareWith() == ShareWith.EVERYONE && s.shareLikes());
            if (!allowed) continue;
            ReactorDto dto = new ReactorDto(id.toString(), p.displayName(), p.avatarUrl(), types.getOrDefault(id, "LIKE"),
                    a == null ? "NONE" : a.tier().name(), a != null && a.viewerFollows());
            (a != null ? known : strangers).add(dto);
        }
        known.sort(Comparator.comparingDouble((ReactorDto d) -> -strengthOf(rel, d.userId())));
        List<ReactorDto> all = new ArrayList<>(known);
        all.addAll(strangers);
        int n = Math.max(1, Math.min(limit, 100));
        return new ReactorsPage(all.subList(0, Math.min(n, all.size())), all.size(), null);
    }

    private double strengthOf(Map<UUID, Actor> rel, String id) {
        Actor a = rel.get(UUID.fromString(id));
        return a == null ? 0 : a.strength() * a.tier().weight(props.getSocial());
    }

    // ═════════════════════════════════════════════════════════════════════════
    //  Why am I seeing this? (§4.8)
    // ═════════════════════════════════════════════════════════════════════════

    public WhySeeingThis why(UUID viewer, UUID postId) { return why(viewer, postId, null); }

    /** Also answers for research papers and questions ({@code contentType} optional: detected from the id when omitted). */
    public WhySeeingThis why(UUID viewer, UUID postId, String contentType) {
        FeedTargets.Target target = targets.require(postId, FeedTargets.parse(contentType));
        requireVisible(viewer, target);
        Optional<FeedLogStore.StoryLog> logged = logStore.latestFor(viewer, postId);
        List<String> codes = new ArrayList<>(logged.map(l -> l.reasonCodes() == null || l.reasonCodes().isBlank()
                ? List.<String>of() : Arrays.asList(l.reasonCodes().split(","))).orElse(List.of()));
        // Nothing logged (a Reel reached through the Reels engine, a deep link, search…): derive the honest reasons LIVE
        // from what is true today, so "Why am I seeing this?" never answers with a bare "Recommended" for a followed creator.
        if (codes.isEmpty()) codes.addAll(liveReasonCodes(viewer, target));

        // Re-check live: the actors named must still be allowed to be named today (§3.4 retroactive effect)
        Map<String, Object> actorParams = new LinkedHashMap<>();
        try {
            Graph g = relationships.graphOf(viewer);
            ViewerFilter f = eligibility.filterFor(viewer);
            Map<UUID, StoryDecision> d = socialContext.assemble(g, f,
                    List.of(new PostRef(postId, target.authorId(), target.entityType(), contentClassOf(target), target.reel(), target.createdAt())),
                    Instant.now());
            StoryDecision sd = d.get(postId);
            if (sd != null) {
                actorParams.put("name", sd.headlineActors().get(0).displayName());
                actorParams.put("actorId", sd.headlineActors().get(0).id().toString());
                actorParams.put("count", sd.totalActorCount());
            }
        } catch (Exception e) { log.debug("[WHY] live social check skipped: {}", e.getMessage()); }

        List<ReasonDto> reasons = new ArrayList<>();
        boolean friendReason = false;
        for (String code : codes) {
            switch (code) {
                case "FRIEND_LIKED", "FRIEND_REACTED", "FRIEND_COMMENTED", "FRIEND_REPLIED", "FRIEND_SHARED", "FRIEND_ANSWERED", "FRIEND_REEL_ACTIVITY" -> {
                    if (!actorParams.isEmpty()) { reasons.add(new ReasonDto(code, "why." + code.toLowerCase(), actorParams)); friendReason = true; }
                }
                case "TOPIC_MATCH" -> reasons.add(new ReasonDto(code, "why.topic_match", target.topicId() == null ? Map.of() : Map.of("topicId", target.topicId())));
                case "FOLLOWED_AUTHOR" -> reasons.add(new ReasonDto(code, "why.followed_author", Map.of()));
                case "TRENDING" -> reasons.add(new ReasonDto(code, "why.trending", Map.of()));
                case "NEW_CONTENT" -> reasons.add(new ReasonDto(code, "why.new_content", Map.of()));
                case "DISCOVERY", "CLOSE_FRIEND", "ORIGINAL", "RECOMMENDED" -> { /* covered by the generic reason below */ }
                default -> { }
            }
        }
        if (reasons.isEmpty()) reasons.add(new ReasonDto("RECOMMENDED", "why.recommended", Map.of()));

        List<ControlDto> controls = new ArrayList<>();
        controls.add(new ControlDto("SHOW_FEWER", "why.control.show_fewer", target.type() == FeedTargets.Type.POST
                ? Map.of("postId", postId.toString()) : Map.of("postId", postId.toString(), "contentType", target.type().name())));
        if (target.topicId() != null) controls.add(new ControlDto("MUTE_TOPIC", "why.control.mute_topic", Map.of("topicId", target.topicId())));
        if (friendReason) controls.add(new ControlDto("MUTE_FRIEND_ACTIVITY", "why.control.mute_friend_activity", actorParams));
        controls.add(new ControlDto("MANAGE_PREFERENCES", "why.control.manage", Map.of()));
        return new WhySeeingThis(postId.toString(), reasons, controls, target.type().name());
    }

    // ── helpers ──────────────────────────────────────────────────────────────

    /** Reasons that are verifiably true right now: followed creator, a topic the viewer engages with, fresh content. */
    private List<String> liveReasonCodes(UUID viewer, FeedTargets.Target t) {
        List<String> out = new ArrayList<>();
        try {
            Graph g = relationships.graphOf(viewer);
            if (t.authorId() != null && g.follows(t.authorId())) out.add("FOLLOWED_AUTHOR");
        } catch (Exception e) { log.debug("[WHY] live follow check skipped: {}", e.getMessage()); }
        try {
            if (t.topicId() != null) {
                TopicScoreStore.Score sc = topicScores.of(viewer).get(t.topicId());
                if (sc != null && (sc.longTerm() > 0 || sc.shortTerm() > 0)) out.add("TOPIC_MATCH");
            }
        } catch (Exception e) { log.debug("[WHY] live topic check skipped: {}", e.getMessage()); }
        if (t.createdAt() != null && t.createdAt().isAfter(Instant.now().minus(java.time.Duration.ofHours(48)))) out.add("NEW_CONTENT");
        return out;
    }

    private void requireVisible(UUID viewer, FeedTargets.Target t) {
        if (t.post() != null) { requireVisible(viewer, t.post()); return; }
        ViewerFilter f = eligibility.filterFor(viewer);
        Graph g = relationships.graphOf(viewer);
        Set<UUID> ok = eligibility.eligiblePosts(f, List.of(new PostFacts(t.id(), t.authorId(), t.published() ? "PUBLISHED" : "UNPUBLISHED",
                t.visibility(), t.topicId(), t.entityType())), g.following(), null);
        if (!ok.contains(t.id())) throw new ResourceNotFoundException("Content not found.");   // never reveal why
    }

    private static ContentClass contentClassOf(FeedTargets.Target t) {
        return switch (t.type()) {
            case RESEARCH -> ContentClass.RESEARCH;
            case QUESTION -> ContentClass.DISCUSSION;
            case POST -> t.reel() ? ContentClass.REEL : ContentClass.GENERAL;
        };
    }

    private void requireVisible(UUID viewer, PostByIdEntity post) {
        ViewerFilter f = eligibility.filterFor(viewer);
        Graph g = relationships.graphOf(viewer);
        Set<UUID> ok = eligibility.eligiblePosts(f, List.of(new PostFacts(post.getId(), post.getAuthorId(), post.getStatus(),
                post.getVisibility(), post.getTopicId(), "POST")), g.following(), null);
        if (!ok.contains(post.getId())) throw new ResourceNotFoundException("Post not found.");   // never reveal why
    }

    private static UUID uuid(String s) { try { return s == null ? null : UUID.fromString(s); } catch (Exception e) { return null; } }

    private static int clamp(Integer v, int lo, int hi) { return v == null ? 0 : Math.max(lo, Math.min(hi, v)); }
}
