package ak.dev.nibras.app.feed.reels.viewer;

import ak.dev.nibras.app.feed.reels.viewer.ReelViewerDtos.FollowState;
import org.junit.jupiter.api.Test;

import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** PA-B: the reel item's author.followState emits REQUESTED for a pending request (docs/privacy/PRIVATE_ACCOUNTS.md §1.1). */
class ReelFollowStateRequestedTest {

    final UUID me = UUID.randomUUID(), a = UUID.randomUUID();

    @Test
    void requestedFromAPendingRequest() {
        assertThat(ReelItemEnricher.followState(me, a, Set.of(), Set.of(), Set.of(a))).isEqualTo(FollowState.REQUESTED);
        assertThat(ReelItemEnricher.followState(me, a, Set.of(), Set.of(a), Set.of(a)))
                .as("REQUESTED wins over FOLLOWS_YOU").isEqualTo(FollowState.REQUESTED);
        assertThat(ReelItemEnricher.followState(me, a, Set.of(a), Set.of(), Set.of(a)))
                .as("a real follow wins over a stale request").isEqualTo(FollowState.FOLLOWING);
        assertThat(ReelItemEnricher.followState(me, me, Set.of(), Set.of(), Set.of(me))).isEqualTo(FollowState.SELF);
        assertThat(ReelItemEnricher.followState(null, a, Set.of(), Set.of(), Set.of(a))).isEqualTo(FollowState.NONE);
    }

    @Test
    void theOldFourArgumentFormIsUnchanged() {
        assertThat(ReelItemEnricher.followState(me, a, Set.of(), Set.of(a))).isEqualTo(FollowState.FOLLOWS_YOU);
    }
}
