package ak.dev.nibras.app.feed.core;

import ak.dev.nibras.app.feed.core.SocialModels.Actor;
import ak.dev.nibras.app.feed.core.SocialModels.CommentCandidate;
import ak.dev.nibras.app.feed.core.SocialModels.CommentSignals;
import ak.dev.nibras.app.feed.core.SocialModels.FeaturedComment;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class CommentPolicyTest {

    private static final Instant T = Instant.parse("2026-12-19T10:00:00Z");

    private CommentCandidate c(UUID author, double q, Actor social, boolean pinned, boolean byAuthor, boolean lang) {
        return new CommentCandidate(UUID.randomUUID(), author, "text", T, 1, 0, q, lang, pinned, byAuthor, social);
    }

    private Actor friend(double strength) {
        return new Actor(UUID.randomUUID(), "F", null, RelationshipTier.MUTUAL, strength);
    }

    @Test @DisplayName("§5.3 a thoughtful comment outscores spam, toxicity and one-word noise")
    void quality() {
        double good = CommentPolicy.quality(new CommentSignals(180, 3, 12, true, true, 0, 0));
        double noise = CommentPolicy.quality(new CommentSignals(4, 0, 0, false, true, 0, 0));
        double spam = CommentPolicy.quality(new CommentSignals(180, 0, 0, false, true, 1.0, 0));
        double toxic = CommentPolicy.quality(new CommentSignals(180, 0, 0, false, true, 0, 1.0));
        assertThat(good).isGreaterThan(noise).isGreaterThan(spam).isGreaterThan(toxic);
        assertThat(spam).isZero();
        assertThat(CommentPolicy.quality(new CommentSignals(5000, 0, 0, false, false, 0, 0)))
                .isLessThan(CommentPolicy.quality(new CommentSignals(300, 0, 0, false, false, 0, 0)));
    }

    @Test @DisplayName("§5.2 a friend's comment wins over a higher-quality stranger's, and up to two friends show")
    void socialFirst() {
        Actor f1 = friend(0.9), f2 = friend(0.5), f3 = friend(0.2);
        CommentCandidate stranger = c(UUID.randomUUID(), 0.95, null, false, false, true);
        CommentCandidate a = c(UUID.randomUUID(), 0.2, f1, false, false, false);
        CommentCandidate b = c(UUID.randomUUID(), 0.3, f2, false, false, false);
        CommentCandidate d = c(UUID.randomUUID(), 0.9, f3, false, false, true);
        List<FeaturedComment> out = CommentPolicy.select(List.of(stranger, d, b, a), null);
        assertThat(out).hasSize(2);
        assertThat(out).allMatch(FeaturedComment::social);
        assertThat(out.get(0).comment()).isSameAs(a);          // strongest relationship first
        assertThat(out.get(1).comment()).isSameAs(b);
    }

    @Test @DisplayName("the same friend never fills both featured slots")
    void distinctFriends() {
        Actor f = friend(0.9);
        UUID who = UUID.randomUUID();
        List<FeaturedComment> out = CommentPolicy.select(List.of(
                c(who, 0.5, f, false, false, true), c(who, 0.6, f, false, false, true)), null);
        assertThat(out).hasSize(1);
    }

    @Test @DisplayName("§5.1 the viewer's own comment is never social context")
    void ownCommentExcluded() {
        UUID viewer = UUID.randomUUID();
        Actor me = friend(1.0);
        List<FeaturedComment> out = CommentPolicy.select(List.of(c(viewer, 0.9, me, false, false, true)), viewer);
        assertThat(out).isEmpty();
    }

    @Test @DisplayName("§5.2 no friend → the author's pinned comment beats the top community comment")
    void authorPinned() {
        CommentCandidate community = c(UUID.randomUUID(), 0.9, null, false, false, true);
        CommentCandidate pinned = c(UUID.randomUUID(), 0.1, null, true, true, true);
        List<FeaturedComment> out = CommentPolicy.select(List.of(community, pinned), null);
        assertThat(out).hasSize(1);
        assertThat(out.get(0).reason()).isEqualTo("AUTHOR_PINNED");
    }

    @Test @DisplayName("§5.2 community comments need the minimum quality; otherwise show nothing")
    void communityThreshold() {
        assertThat(CommentPolicy.select(List.of(c(UUID.randomUUID(), 0.1, null, false, false, true)), null)).isEmpty();
        List<FeaturedComment> out = CommentPolicy.select(List.of(
                c(UUID.randomUUID(), 0.5, null, false, false, false),
                c(UUID.randomUUID(), 0.52, null, false, false, true)), null);
        assertThat(out).hasSize(1);
        assertThat(out.get(0).reason()).isEqualTo("TOP_COMMUNITY");
    }

    @Test @DisplayName("§5.2 a close friend's short comment is still featured (min length applies to non-social only)")
    void closeFriendShort() {
        Actor close = new Actor(UUID.randomUUID(), "Close", null, RelationshipTier.CLOSE_FRIEND, 0.9);
        List<FeaturedComment> out = CommentPolicy.select(List.of(c(UUID.randomUUID(), 0.01, close, false, false, false)), null);
        assertThat(out).hasSize(1);
    }
}
