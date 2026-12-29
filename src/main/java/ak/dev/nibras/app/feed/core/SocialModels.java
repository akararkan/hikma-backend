package ak.dev.nibras.app.feed.core;

import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/** Plain value types shared by the social-context pipeline. No framework types: unit-testable. */
public final class SocialModels {

    private SocialModels() { }

    /** A person who may appear in a social-context header, already resolved against the viewer. */
    public record Actor(UUID id, String displayName, String avatarUrl,
                        RelationshipTier tier, double strength,
                        boolean viewerFollows, boolean actorFollows) {

        /** Convenience: derive the follow directions from the tier (close friends count as mutual). */
        public Actor(UUID id, String displayName, String avatarUrl, RelationshipTier tier, double strength) {
            this(id, displayName, avatarUrl, tier, strength,
                    tier == RelationshipTier.MUTUAL || tier == RelationshipTier.FOLLOWING || tier == RelationshipTier.CLOSE_FRIEND,
                    tier == RelationshipTier.MUTUAL || tier == RelationshipTier.FOLLOWER || tier == RelationshipTier.CLOSE_FRIEND);
        }

        public Actor withProfile(String name, String avatar) {
            return new Actor(id, name, avatar, tier, strength, viewerFollows, actorFollows);
        }
    }

    /** The actor's own activity-sharing choices (spec §3.4 {@code user_privacy_settings}). */
    public record ActivitySettings(ShareWith shareWith, boolean shareLikes, boolean shareComments, boolean shareShares) {
        public static final ActivitySettings DEFAULT = new ActivitySettings(ShareWith.FOLLOWERS, true, true, true);
    }

    public enum ShareWith { EVERYONE, FOLLOWERS, MUTUALS, NOBODY;
        public static ShareWith parse(String s) {
            try { return valueOf(s.trim().toUpperCase()); } catch (Exception e) { return FOLLOWERS; }
        }
    }

    /** One stored engagement action (a {@code social_activity} row). */
    public record SocialAction(UUID id, UUID actorId, ActionType type, boolean hasCaption,
                               String reactionType, UUID commentId, Instant at) { }

    /** An action that has passed every privacy / eligibility check for THIS viewer. */
    public record EligibleAction(SocialAction action, Actor actor) { }

    /** The outcome of story assembly for one post and one viewer (spec §3.6). */
    public record StoryDecision(StoryType type,
                                ActionType primary,
                                List<Actor> headlineActors,
                                int totalActorCount,
                                List<EligibleAction> primaryActions,
                                Set<UUID> allActorIds,
                                double socialRaw,
                                double socialBoost,
                                List<String> reasonCodes,
                                boolean viewerFollowsAuthor,
                                List<EligibleAction> actions) {

        /** The friend-activity type this context would carry if it were the headline. */
        public StoryType contextType() {
            return StoryType.forPrimary(primary, false);
        }
    }

    /** Raw numbers describing one comment, for quality scoring (spec §5.3). */
    public record CommentSignals(int textLength, int replies, int likes,
                                 boolean authorEngaged, boolean languageMatch,
                                 double spamRisk, double toxicityRisk) { }

    /** A comment that already passed the §5.1 eligibility checks. */
    public record CommentCandidate(UUID commentId, UUID authorId, String text, Instant createdAt,
                                   int likes, int replies, double quality,
                                   boolean languageMatch, boolean pinnedByAuthor, boolean byPostAuthor,
                                   Actor socialActor) {
        public boolean isSocial() { return socialActor != null; }
    }

    /** What the card shows under the post, with the reason it was chosen. */
    public record FeaturedComment(CommentCandidate comment, boolean social, String reason) { }
}
