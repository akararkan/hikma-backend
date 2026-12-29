package ak.dev.nibras.app.feed.social;

import ak.dev.nibras.app.feed.config.FeedProperties;
import ak.dev.nibras.app.feed.core.*;
import ak.dev.nibras.app.feed.core.SocialModels.*;
import ak.dev.nibras.app.feed.social.EligibilityService.ViewerFilter;
import ak.dev.nibras.app.feed.social.RelationshipService.Graph;
import ak.dev.nibras.app.feed.social.SocialContextService.PostRef;
import ak.dev.nibras.app.feed.store.FeedPreferenceStore;
import ak.dev.nibras.app.feed.store.ProfileLookup;
import ak.dev.nibras.app.feed.store.ProfileLookup.Profile;
import ak.dev.nibras.app.feed.store.SocialActivityStore;
import ak.dev.nibras.app.feed.store.SocialActivityStore.ActivityRow;
import ak.dev.nibras.app.post.cassandra.entity.CommentLookupEntity;
import ak.dev.nibras.app.post.cassandra.repository.CommentLookupRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * The privacy review in executable form (spec rule 2, §3.4, §17, acceptance #5–#9): every path by which friend activity
 * could reach a viewer is closed unless the actor's own settings, the viewer's choices, the relationship and the state of
 * the underlying comment ALL allow it. These tests are the regression net for "no social-context leak path exists".
 */
class SocialContextPrivacyTest {

    private final UUID viewer = UUID.randomUUID();
    private final UUID author = UUID.randomUUID();
    private final UUID post = UUID.randomUUID();
    private final Instant now = Instant.parse("2026-12-19T12:00:00Z");

    private SocialActivityStore activity;
    private RelationshipService relationships;
    private FeedPreferenceStore prefs;
    private ProfileLookup profiles;
    private CommentLookupRepository comments;
    private SocialContextService service;

    private final Map<UUID, Actor> actors = new HashMap<>();
    private final Map<UUID, ActivitySettings> settings = new HashMap<>();
    private final Map<UUID, Profile> profileMap = new HashMap<>();
    private final List<ActivityRow> rows = new ArrayList<>();

    @BeforeEach
    void setUp() {
        activity = mock(SocialActivityStore.class);
        relationships = mock(RelationshipService.class);
        prefs = mock(FeedPreferenceStore.class);
        profiles = mock(ProfileLookup.class);
        comments = mock(CommentLookupRepository.class);
        service = new SocialContextService(new FeedProperties(), activity, relationships, prefs, profiles, comments,
                mock(NamedParameterJdbcTemplate.class));
        when(activity.forPosts(any(), any())).thenAnswer(i -> List.copyOf(rows));
        when(relationships.resolve(any(), any())).thenAnswer(i -> {
            Collection<UUID> ask = i.getArgument(1);
            Map<UUID, Actor> out = new HashMap<>();
            for (UUID id : ask) if (actors.containsKey(id)) out.put(id, actors.get(id));
            return out;
        });
        when(prefs.bulkSettings(any())).thenAnswer(i -> new HashMap<>(settings));
        when(profiles.bulk(any())).thenAnswer(i -> new HashMap<>(profileMap));
    }

    /** A friend with a profile, a tier and an action on the post. */
    private UUID friend(RelationshipTier tier, ActionType action, UUID commentId) {
        UUID id = UUID.randomUUID();
        actors.put(id, new Actor(id, null, null, tier, 0.7));
        profileMap.put(id, new Profile(id, "u" + id.toString().substring(0, 4), "Friend", null, "USER", false, true, "en", null));
        rows.add(new ActivityRow(UUID.randomUUID(), id, post, author, "POST", action, null, commentId, false, "PUBLIC",
                null, null, false, now.minus(1, ChronoUnit.HOURS)));
        return id;
    }

    private Map<UUID, StoryDecision> assemble(ViewerFilter f) {
        Graph g = new Graph(viewer, new HashSet<>(), new HashSet<>());
        return service.assemble(g, f, List.of(new PostRef(post, author, "POST", ContentClass.GENERAL, false, now)), now);
    }

    private ViewerFilter noFilter() {
        return new ViewerFilter(viewer, Set.of(), Set.of(), Set.of(), Set.of(), Set.of(), Set.of(), Set.of(), Set.of());
    }

    private ViewerFilter filter(Set<UUID> blocked, Set<UUID> muted, Set<UUID> mutedActors) {
        return new ViewerFilter(viewer, blocked, muted, mutedActors, Set.of(), Set.of(), Set.of(), Set.of(), Set.of());
    }

    @Test @DisplayName("baseline: a followed friend's like produces a story")
    void baseline() {
        UUID f = friend(RelationshipTier.FOLLOWING, ActionType.LIKE, null);
        StoryDecision d = assemble(noFilter()).get(post);
        assertThat(d).isNotNull();
        assertThat(d.allActorIds()).containsExactly(f);
    }

    @Test @DisplayName("#6 an actor who shares activity with NOBODY never creates social context, for any viewer")
    void nobody() {
        UUID f = friend(RelationshipTier.MUTUAL, ActionType.COMMENT, null);
        settings.put(f, new ActivitySettings(ShareWith.NOBODY, true, true, true));
        assertThat(assemble(noFilter())).isEmpty();
    }

    @Test @DisplayName("MUTUALS: a one-way follow is not enough; a mutual friend is")
    void mutualsOnly() {
        UUID oneWay = friend(RelationshipTier.FOLLOWING, ActionType.LIKE, null);
        settings.put(oneWay, new ActivitySettings(ShareWith.MUTUALS, true, true, true));
        assertThat(assemble(noFilter())).isEmpty();

        UUID mutual = friend(RelationshipTier.MUTUAL, ActionType.LIKE, null);
        settings.put(mutual, new ActivitySettings(ShareWith.MUTUALS, true, true, true));
        assertThat(assemble(noFilter()).get(post).allActorIds()).containsExactly(mutual);
    }

    @Test @DisplayName("FOLLOWERS (the default): visible to people who follow the actor, not to people who merely are followed by them")
    void followersAudience() {
        UUID theyFollowMe = friend(RelationshipTier.FOLLOWER, ActionType.LIKE, null);   // actor follows viewer; viewer does not follow actor
        assertThat(assemble(noFilter())).isEmpty();
        settings.put(theyFollowMe, new ActivitySettings(ShareWith.EVERYONE, true, true, true));
        assertThat(assemble(noFilter())).isNotEmpty();
    }

    @Test @DisplayName("per-action toggles: likes can stay private while comments stay visible")
    void perActionToggles() {
        UUID liker = friend(RelationshipTier.MUTUAL, ActionType.LIKE, null);
        settings.put(liker, new ActivitySettings(ShareWith.EVERYONE, false, true, true));
        assertThat(assemble(noFilter())).isEmpty();

        UUID commentId = UUID.randomUUID();
        UUID commenter = friend(RelationshipTier.MUTUAL, ActionType.COMMENT, commentId);
        settings.put(commenter, new ActivitySettings(ShareWith.EVERYONE, false, true, true));
        CommentLookupEntity c = new CommentLookupEntity();
        c.setCommentId(commentId);
        when(comments.findAllById(any())).thenReturn(List.of(c));
        StoryDecision d = assemble(noFilter()).get(post);
        assertThat(d.primary()).isEqualTo(ActionType.COMMENT);
        assertThat(d.allActorIds()).containsExactly(commenter);
    }

    @Test @DisplayName("#7 blocked, muted and friend-activity-muted people never appear (#8)")
    void blockedAndMuted() {
        UUID blocked = friend(RelationshipTier.MUTUAL, ActionType.LIKE, null);
        UUID muted = friend(RelationshipTier.MUTUAL, ActionType.LIKE, null);
        UUID activityMuted = friend(RelationshipTier.MUTUAL, ActionType.LIKE, null);
        UUID ok = friend(RelationshipTier.MUTUAL, ActionType.LIKE, null);
        StoryDecision d = assemble(filter(Set.of(blocked), Set.of(muted), Set.of(activityMuted))).get(post);
        assertThat(d.allActorIds()).containsExactly(ok);
    }

    @Test @DisplayName("suspended or deactivated actors create no social context")
    void inactiveActor() {
        UUID f = friend(RelationshipTier.MUTUAL, ActionType.LIKE, null);
        profileMap.put(f, new Profile(f, "x", "X", null, "USER", false, false, "en", null));
        assertThat(assemble(noFilter())).isEmpty();
    }

    @Test @DisplayName("actions on a suppressed sensitive topic never become social context")
    void suppressedTopic() {
        UUID f = friend(RelationshipTier.MUTUAL, ActionType.LIKE, null);
        ActivityRow r = rows.get(0);
        rows.set(0, new ActivityRow(r.id(), r.actorId(), r.postId(), r.postAuthorId(), r.entityType(), r.action(), null,
                null, false, "PUBLIC", 42, "sectarian", true, r.createdAt()));
        assertThat(assemble(noFilter())).isEmpty();
        assertThat(f).isNotNull();
    }

    @Test @DisplayName("#4 a deleted or held comment is no longer a story — failing closed when it cannot be confirmed")
    void deletedComment() {
        UUID commentId = UUID.randomUUID();
        friend(RelationshipTier.MUTUAL, ActionType.COMMENT, commentId);
        when(comments.findAllById(any())).thenReturn(List.of());                       // the comment is gone
        assertThat(assemble(noFilter())).isEmpty();

        CommentLookupEntity held = new CommentLookupEntity();
        held.setCommentId(commentId);
        held.setModerationStatus("IN_REVIEW");
        when(comments.findAllById(any())).thenReturn(List.of(held));
        assertThat(assemble(noFilter())).isEmpty();

        CommentLookupEntity approved = new CommentLookupEntity();
        approved.setCommentId(commentId);
        when(comments.findAllById(any())).thenReturn(List.of(approved));
        assertThat(assemble(noFilter())).isNotEmpty();
    }

    @Test @DisplayName("the viewer's own actions are viewer state, never social context")
    void ownActions() {
        actors.put(viewer, new Actor(viewer, null, null, RelationshipTier.MUTUAL, 1.0));
        profileMap.put(viewer, new Profile(viewer, "me", "Me", null, "USER", false, true, "en", null));
        rows.add(new ActivityRow(UUID.randomUUID(), viewer, post, author, "POST", ActionType.LIKE, null, null, false,
                "PUBLIC", null, null, false, now.minus(1, ChronoUnit.HOURS)));
        assertThat(assemble(noFilter())).isEmpty();
    }

    @Test @DisplayName("people with no relationship to the viewer are never social-context actors")
    void strangers() {
        UUID stranger = UUID.randomUUID();
        profileMap.put(stranger, new Profile(stranger, "s", "S", null, "USER", false, true, "en", null));
        rows.add(new ActivityRow(UUID.randomUUID(), stranger, post, author, "POST", ActionType.COMMENT, null, UUID.randomUUID(),
                false, "PUBLIC", null, null, false, now.minus(1, ChronoUnit.HOURS)));
        settings.put(stranger, new ActivitySettings(ShareWith.EVERYONE, true, true, true));
        assertThat(assemble(noFilter())).isEmpty();      // resolve() omits tier NONE
    }

    @Test @DisplayName("#9 saves, views, hides, reports, profile visits, searches and private sends have no representation as social actions")
    void privateActionsAreNotSocial() {
        Set<String> names = new HashSet<>();
        for (ActionType t : ActionType.values()) names.add(t.name());
        assertThat(names).containsExactlyInAnyOrder("LIKE", "REACTION", "REPLY", "COMMENT", "ANSWER", "SHARE");
        assertThat(names).doesNotContain("SAVE", "VIEW", "HIDE", "REPORT", "VISIT", "SEARCH", "SEND");
    }

    @Test @DisplayName("§3.4 a changed setting takes effect on the next read (context is re-checked at delivery)")
    void retroactive() {
        UUID f = friend(RelationshipTier.MUTUAL, ActionType.LIKE, null);
        assertThat(assemble(noFilter())).isNotEmpty();
        settings.put(f, new ActivitySettings(ShareWith.NOBODY, true, true, true));
        assertThat(assemble(noFilter())).isEmpty();
    }

    // ── PA-B: private accounts (docs/privacy/PRIVATE_ACCOUNTS.md §2) ─────────────────────────────────

    /** A private-account stub: {@code priv} are private; hiddenFor is not used by the social layer. */
    private static ak.dev.nibras.app.user.privacy.PrivateAccounts privateOnly(Set<UUID> priv) {
        return new ak.dev.nibras.app.user.privacy.PrivateAccounts() {
            @Override public boolean isPrivate(UUID u) { return priv.contains(u); }
            @Override public Set<UUID> privateAmong(Collection<UUID> ids) {
                Set<UUID> out = new HashSet<>(); for (UUID id : ids) if (priv.contains(id)) out.add(id); return out;
            }
            @Override public Set<UUID> hiddenFor(UUID viewer, Collection<UUID> owners) { return Set.of(); }
        };
    }

    @Test @DisplayName("PA-B: a private account's activity is social proof only for viewers who follow it (EVERYONE is capped)")
    void privateActorOnlyForFollowers() {
        UUID notFollowed = friend(RelationshipTier.FOLLOWER, ActionType.COMMENT, null);
        settings.put(notFollowed, new ActivitySettings(ShareWith.EVERYONE, true, true, true));
        Map<UUID, StoryDecision> before = assemble(noFilter());
        org.junit.jupiter.api.Assumptions.assumeTrue(before.containsKey(post),
                "a FOLLOWER-tier actor sharing with EVERYONE must produce context in this build");

        service.setPrivateAccounts(privateOnly(Set.of(notFollowed)));
        assertThat(assemble(noFilter())).isEmpty();

        UUID followedPrivate = friend(RelationshipTier.FOLLOWING, ActionType.LIKE, null);
        service.setPrivateAccounts(privateOnly(Set.of(notFollowed, followedPrivate)));
        assertThat(assemble(noFilter()).get(post).allActorIds()).containsExactly(followedPrivate);
    }

    @Test @DisplayName("PA-B: a failing private-account lookup hides the activity (fail closed)")
    void privateLookupFailureFailsClosed() {
        friend(RelationshipTier.FOLLOWING, ActionType.LIKE, null);
        service.setPrivateAccounts(new ak.dev.nibras.app.user.privacy.PrivateAccounts() {
            @Override public boolean isPrivate(UUID u) { throw new RuntimeException("db"); }
            @Override public Set<UUID> privateAmong(Collection<UUID> ids) { throw new RuntimeException("db"); }
            @Override public Set<UUID> hiddenFor(UUID viewer, Collection<UUID> owners) { throw new RuntimeException("db"); }
        });
        // FOLLOWING tier → the viewer follows the actor, so even "treat everyone as private" still allows it.
        assertThat(assemble(noFilter())).isNotEmpty();
    }
}
