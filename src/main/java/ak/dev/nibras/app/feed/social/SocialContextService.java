package ak.dev.nibras.app.feed.social;

import ak.dev.nibras.app.feed.config.FeedProperties;
import ak.dev.nibras.app.feed.core.*;
import ak.dev.nibras.app.feed.core.SocialModels.*;
import ak.dev.nibras.app.feed.social.EligibilityService.ViewerFilter;
import ak.dev.nibras.app.feed.social.RelationshipService.Graph;
import ak.dev.nibras.app.feed.store.FeedPreferenceStore;
import ak.dev.nibras.app.feed.store.ProfileLookup;
import ak.dev.nibras.app.feed.store.ProfileLookup.Profile;
import ak.dev.nibras.app.feed.store.SocialActivityStore;
import ak.dev.nibras.app.feed.store.SocialActivityStore.ActivityRow;
import ak.dev.nibras.app.post.cassandra.entity.CommentLookupEntity;
import ak.dev.nibras.app.post.cassandra.repository.CommentLookupRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.*;

/**
 * Social-context assembly (spec §3.6) — THE privacy-critical step. For a page of candidate posts it
 * answers: which friend activity may THIS viewer see on each post, and what story does it make?
 *
 * <p>Every action is dropped unless ALL of these hold (rule 2 and §3.4 / §17):</p>
 * <ol>
 *   <li>the action is live — not revoked, not on a suppressed sensitive topic;</li>
 *   <li>the actor is in the viewer's social set (tier ≠ NONE) and is not the viewer;</li>
 *   <li>the actor is not blocked, muted, suspended or deactivated, and the viewer has not
 *       muted their friend-activity;</li>
 *   <li>the actor's own sharing choice allows this viewer ({@link ActivityVisibility});</li>
 *   <li>a comment-type action still points at a visible comment (not deleted, not held);</li>
 *   <li>the viewer may see the post — enforced by {@link EligibilityService} upstream, so a friend's
 *       like never makes a followers-only post visible to someone who cannot see it.</li>
 * </ol>
 * Saves, views, profile visits, searches, hides, reports and private sends are not stored in
 * {@code social_activity} at all, so they cannot appear here (rule 3).
 */
@Slf4j
@Service
public class SocialContextService {

    /** What the assembler needs to know about each candidate post. */
    public record PostRef(UUID postId, UUID authorId, String entityType, ContentClass contentClass,
                          boolean reel, Instant createdAt) { }

    private final FeedProperties props;
    private final SocialActivityStore activity;
    private final RelationshipService relationships;
    private final FeedPreferenceStore prefs;
    private final ProfileLookup profiles;
    private final CommentLookupRepository commentLookup;
    private final NamedParameterJdbcTemplate jdbc;

    public SocialContextService(FeedProperties props, SocialActivityStore activity, RelationshipService relationships,
                                FeedPreferenceStore prefs, ProfileLookup profiles, CommentLookupRepository commentLookup,
                                NamedParameterJdbcTemplate jdbc) {
        this.props = props; this.activity = activity; this.relationships = relationships;
        this.prefs = prefs; this.profiles = profiles; this.commentLookup = commentLookup; this.jdbc = jdbc;
    }

    /** One decision per post that has eligible friend activity; posts without any are absent. */
    public Map<UUID, StoryDecision> assemble(Graph g, ViewerFilter f, Collection<PostRef> posts, Instant now) {
        if (posts == null || posts.isEmpty() || !props.isEnabled()) return Map.of();
        FeedProperties.Social sp = props.getSocial();
        Map<UUID, PostRef> byId = new LinkedHashMap<>();
        int maxWindow = 0;
        for (PostRef p : posts) {
            byId.putIfAbsent(p.postId(), p);
            maxWindow = Math.max(maxWindow, FeedMath.windowHours(sp, p.contentClass()));
        }
        List<ActivityRow> rows = activity.forPosts(byId.keySet(), now.minus(maxWindow, ChronoUnit.HOURS));
        if (rows.isEmpty()) return Map.of();

        List<EligibleAction> eligible = filter(g, f, rows, byId);
        if (eligible.isEmpty()) return Map.of();

        Map<UUID, List<EligibleAction>> perPost = new LinkedHashMap<>();
        for (EligibleAction ea : eligible) {
            UUID postId = postOf(rows, ea);
            if (postId != null) perPost.computeIfAbsent(postId, k -> new ArrayList<>()).add(ea);
        }
        Map<UUID, StoryDecision> out = new LinkedHashMap<>();
        for (var e : perPost.entrySet()) {
            PostRef p = byId.get(e.getKey());
            boolean follows = g.follows(p.authorId());
            StoryDecision d = StoryAssembler.assemble(e.getValue(), follows, p.reel(), p.contentClass(), now, sp);
            if (d != null) out.put(p.postId(), d);
        }
        return out;
    }

    /** Private accounts (docs/privacy/PRIVATE_ACCOUNTS.md §2). Unset (unit tests) = nothing is private. */
    private ak.dev.nibras.app.user.privacy.PrivateAccounts privateAccounts = ak.dev.nibras.app.user.privacy.PrivateAccounts.NONE;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setPrivateAccounts(ak.dev.nibras.app.user.privacy.PrivateAccounts privateAccounts) {
        if (privateAccounts != null) this.privateAccounts = privateAccounts;
    }

    /** The viewer-eligible, privacy-filtered actions with resolved actors. Package-visible for reuse by Reels. */
    public List<EligibleAction> filter(Graph g, ViewerFilter f, List<ActivityRow> rows, Map<UUID, PostRef> posts) {
        Set<UUID> actorIds = new LinkedHashSet<>();
        for (ActivityRow r : rows) actorIds.add(r.actorId());
        actorIds.remove(g.viewer());                                      // own actions are viewer state, never context
        if (actorIds.isEmpty()) return List.of();

        Map<UUID, Actor> actors = relationships.resolve(g, actorIds);     // tier ≠ NONE only
        if (actors.isEmpty()) return List.of();
        Map<UUID, Profile> profile = profiles.bulk(actors.keySet());
        Map<UUID, ActivitySettings> settings = prefs.bulkSettings(actors.keySet());
        Map<UUID, Boolean> commentOk = commentsVisible(rows);
        Set<UUID> privateActors;
        try { privateActors = privateAccounts.privateAmong(actors.keySet()); }
        catch (Exception e) { privateActors = new HashSet<>(actors.keySet()); }   // fail closed: treat as private

        List<EligibleAction> out = new ArrayList<>();
        for (ActivityRow r : rows) {
            Actor a = actors.get(r.actorId());
            if (a == null) continue;
            if (f.blocked().contains(a.id()) || f.muted().contains(a.id()) || f.mutedActors().contains(a.id())) continue;
            Profile pr = profile.get(a.id());
            if (pr == null || !pr.active()) continue;
            if (!ActivityVisibility.allows(settings.get(a.id()), a, r.action())) continue;
            // A private account's activity is social proof only for its approved followers (whatever its
            // activity-sharing audience says): EVERYONE is capped to FOLLOWERS.
            if (privateActors.contains(a.id()) && !a.viewerFollows()) continue;
            if (r.action().carriesComment() && r.commentId() != null
                    && !Boolean.TRUE.equals(commentOk.get(r.commentId()))) continue;
            if (r.suppressed()) continue;

            Actor named = a.withProfile(pr.displayName(), pr.avatarUrl());
            out.add(new EligibleAction(new SocialAction(r.id(), r.actorId(), r.action(), r.hasCaption(),
                    r.reactionType(), r.commentId(), r.createdAt()), named));
        }
        return out;
    }

    private UUID postOf(List<ActivityRow> rows, EligibleAction ea) {
        for (ActivityRow r : rows) if (r.id() != null && r.id().equals(ea.action().id())) return r.postId();
        return null;
    }

    /**
     * A comment-type action is displayable only if its comment / answer still exists, is not deleted or hidden and
     * is not held for moderation (§5.1). Each entity type keeps its comments somewhere else, so each is checked
     * where it lives; anything we cannot confirm is treated as NOT visible (fail closed).
     */
    private Map<UUID, Boolean> commentsVisible(List<ActivityRow> rows) {
        Set<UUID> postComments = new LinkedHashSet<>(), paperComments = new LinkedHashSet<>(), answers = new LinkedHashSet<>();
        for (ActivityRow r : rows) {
            if (!r.action().carriesComment() || r.commentId() == null) continue;
            switch (r.entityType() == null ? "POST" : r.entityType()) {
                case "RESEARCH" -> paperComments.add(r.commentId());
                case "QUESTION" -> answers.add(r.commentId());
                default -> postComments.add(r.commentId());
            }
        }
        Map<UUID, Boolean> ok = new HashMap<>();
        if (!postComments.isEmpty()) {
            try {
                for (CommentLookupEntity c : commentLookup.findAllById(postComments)) {
                    String st = c.getModerationStatus();
                    ok.put(c.getCommentId(), st == null || st.isBlank() || "APPROVED".equalsIgnoreCase(st));
                }
            } catch (Exception e) { log.debug("[SOCIAL] comment visibility lookup failed — failing closed: {}", e.getMessage()); }
        }
        collect(ok, paperComments, """
                SELECT id FROM research_comments WHERE id = ANY(:ids) AND deleted_at IS NULL AND is_hidden = false
                   AND (moderation_status IS NULL OR moderation_status = 'APPROVED')""");
        collect(ok, answers, """
                SELECT id FROM question_answers WHERE id = ANY(:ids) AND deleted_at IS NULL AND published_at IS NOT NULL
                   AND (moderation_status IS NULL OR moderation_status = 'APPROVED')""");
        return ok;
    }

    private void collect(Map<UUID, Boolean> ok, Set<UUID> ids, String sql) {
        if (ids.isEmpty()) return;
        try {
            jdbc.query(sql, new MapSqlParameterSource("ids", ids.toArray(UUID[]::new)),
                    rs -> { ok.put(UUID.fromString(rs.getString("id")), true); });
        } catch (Exception e) { log.debug("[SOCIAL] visibility lookup failed — failing closed: {}", e.getMessage()); }
    }
}
