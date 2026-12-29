package ak.dev.nibras.app.feed.core;

import ak.dev.nibras.app.feed.config.FeedProperties;
import ak.dev.nibras.app.feed.core.SocialModels.Actor;
import ak.dev.nibras.app.feed.core.SocialModels.EligibleAction;
import ak.dev.nibras.app.feed.core.SocialModels.SocialAction;
import ak.dev.nibras.app.feed.core.SocialModels.StoryDecision;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** Acceptance tests #1, #2, #3, #10 and the §3.6 / §3.8 scenarios. */
class StoryAssemblerTest {

    private final FeedProperties props = new FeedProperties();
    private final FeedProperties.Social p = props.getSocial();
    private final Instant now = Instant.parse("2026-12-19T12:00:00Z");

    private Actor actor(String name, RelationshipTier tier, double strength) {
        return new Actor(UUID.randomUUID(), name, null, tier, strength);
    }

    private EligibleAction act(Actor a, ActionType t, long hoursAgo) {
        return new EligibleAction(new SocialAction(UUID.randomUUID(), a.id(), t, false, null,
                t.carriesComment() ? UUID.randomUUID() : null, now.minus(hoursAgo, ChronoUnit.HOURS)), a);
    }

    private StoryDecision assemble(List<EligibleAction> acts, boolean follows) {
        return StoryAssembler.assemble(acts, follows, false, ContentClass.GENERAL, now, p);
    }

    @Test @DisplayName("#1 a followed account liked a stranger's post → FRIEND_LIKED with that actor")
    void friendLiked() {
        Actor sara = actor("Sara", RelationshipTier.FOLLOWING, 0.6);
        StoryDecision d = assemble(List.of(act(sara, ActionType.LIKE, 1)), false);
        assertThat(d.type()).isEqualTo(StoryType.FRIEND_LIKED);
        assertThat(d.headlineActors()).containsExactly(sara);
        assertThat(d.totalActorCount()).isEqualTo(1);
    }

    @Test @DisplayName("#2 three followed accounts liked the same post → ONE story, two named + 1 other")
    void aggregatesLikes() {
        Actor a = actor("A", RelationshipTier.FOLLOWING, 0.9);
        Actor b = actor("B", RelationshipTier.FOLLOWING, 0.7);
        Actor c = actor("C", RelationshipTier.FOLLOWING, 0.2);
        StoryDecision d = assemble(List.of(act(a, ActionType.LIKE, 1), act(b, ActionType.LIKE, 2), act(c, ActionType.LIKE, 3)), false);
        assertThat(d.type()).isEqualTo(StoryType.FRIEND_LIKED);
        assertThat(d.headlineActors()).extracting(Actor::displayName).containsExactly("A", "B");
        assertThat(d.totalActorCount()).isEqualTo(3);                         // "A, B and 1 other"
        assertThat(d.totalActorCount() - d.headlineActors().size()).isEqualTo(1);
    }

    @Test @DisplayName("#3 a mutual friend commented → FRIEND_COMMENTED")
    void commented() {
        Actor sara = actor("Sara", RelationshipTier.MUTUAL, 0.8);
        StoryDecision d = assemble(List.of(act(sara, ActionType.COMMENT, 1)), false);
        assertThat(d.type()).isEqualTo(StoryType.FRIEND_COMMENTED);
    }

    @Test @DisplayName("#10 like + comment on one post → primary action is the comment")
    void commentBeatsLike() {
        Actor sara = actor("Sara", RelationshipTier.MUTUAL, 0.8);
        Actor omar = actor("Omar", RelationshipTier.FOLLOWING, 0.9);
        StoryDecision d = assemble(List.of(act(omar, ActionType.LIKE, 1), act(sara, ActionType.COMMENT, 2)), false);
        assertThat(d.primary()).isEqualTo(ActionType.COMMENT);
        assertThat(d.type()).isEqualTo(StoryType.FRIEND_COMMENTED);
        assertThat(d.headlineActors()).containsExactly(sara);                 // only people who commented are named
    }

    @Test @DisplayName("§3.8 a friend who likes then comments is ONE story and the primary upgrades")
    void likeThenCommentSameActor() {
        Actor sara = actor("Sara", RelationshipTier.MUTUAL, 0.8);
        StoryDecision d = assemble(List.of(act(sara, ActionType.LIKE, 5), act(sara, ActionType.COMMENT, 1)), false);
        assertThat(d.primary()).isEqualTo(ActionType.COMMENT);
        assertThat(d.allActorIds()).hasSize(1);
    }

    @Test @DisplayName("priority share > comment > reply > reaction > like")
    void priorityOrder() {
        Actor x = actor("X", RelationshipTier.MUTUAL, 0.5);
        for (ActionType hi : List.of(ActionType.SHARE, ActionType.COMMENT, ActionType.REPLY, ActionType.REACTION)) {
            ActionType lowerOne = ActionType.values()[hi.ordinal() == 0 ? 0 : hi.ordinal() - 1];
            assertThat(hi.priority()).isGreaterThan(ActionType.LIKE.priority());
        }
        assertThat(ActionType.SHARE.priority()).isGreaterThan(ActionType.COMMENT.priority());
        assertThat(ActionType.COMMENT.priority()).isGreaterThan(ActionType.REPLY.priority());
        assertThat(ActionType.REPLY.priority()).isGreaterThan(ActionType.REACTION.priority());
        assertThat(ActionType.REACTION.priority()).isGreaterThan(ActionType.LIKE.priority());
    }

    @Test @DisplayName("§3.6.5 viewer follows the author → ORIGINAL, social context still attached")
    void followedAuthorIsOriginal() {
        Actor sara = actor("Sara", RelationshipTier.MUTUAL, 0.8);
        StoryDecision d = assemble(List.of(act(sara, ActionType.LIKE, 1)), true);
        assertThat(d.type()).isEqualTo(StoryType.ORIGINAL);
        assertThat(d.headlineActors()).containsExactly(sara);
        assertThat(d.reasonCodes()).contains("FOLLOWED_AUTHOR", "FRIEND_LIKED");
    }

    @Test @DisplayName("§3.8 a follower (tier 0.4) counts only when the flag is on, and weighs less")
    void followerTier() {
        Actor follower = actor("F", RelationshipTier.FOLLOWER, 0.5);
        assertThat(assemble(List.of(act(follower, ActionType.LIKE, 1)), false)).isNotNull();
        p.setIncludeFollowers(false);
        assertThat(assemble(List.of(act(follower, ActionType.LIKE, 1)), false)).isNull();
        p.setIncludeFollowers(true);

        Actor mutual = actor("M", RelationshipTier.MUTUAL, 0.5);
        double f = assemble(List.of(act(follower, ActionType.LIKE, 1)), false).socialRaw();
        double m = assemble(List.of(act(mutual, ActionType.LIKE, 1)), false).socialRaw();
        assertThat(m).isGreaterThan(f);
    }

    @Test @DisplayName("actions outside the social window W do not create a story")
    void windowEnforced() {
        Actor sara = actor("Sara", RelationshipTier.MUTUAL, 0.8);
        assertThat(assemble(List.of(act(sara, ActionType.LIKE, 100)), false)).isNull();                  // 72h window
        assertThat(StoryAssembler.assemble(List.of(act(sara, ActionType.LIKE, 100)), false, false,
                ContentClass.RESEARCH, now, p)).isNotNull();                                              // 7d for research
    }

    @Test @DisplayName("a more recent action carries a larger social score")
    void recencyMatters() {
        Actor sara = actor("Sara", RelationshipTier.MUTUAL, 0.8);
        double fresh = assemble(List.of(act(sara, ActionType.COMMENT, 1)), false).socialRaw();
        double stale = assemble(List.of(act(sara, ActionType.COMMENT, 48)), false).socialRaw();
        assertThat(fresh).isGreaterThan(stale);
    }

    @Test @DisplayName("Reel activity maps to FRIEND_REEL_ACTIVITY")
    void reelStory() {
        Actor sara = actor("Sara", RelationshipTier.MUTUAL, 0.8);
        StoryDecision d = StoryAssembler.assemble(List.of(act(sara, ActionType.LIKE, 1)), false, true,
                ContentClass.REEL, now, p);
        assertThat(d.type()).isEqualTo(StoryType.FRIEND_REEL_ACTIVITY);
    }

    @Test @DisplayName("no actions → no story")
    void empty() {
        assertThat(assemble(new ArrayList<>(), false)).isNull();
        assertThat(assemble(null, false)).isNull();
    }
}
