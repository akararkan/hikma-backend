package ak.dev.nibras.app.guest.project;

import ak.dev.nibras.app.post.cassandra.entity.PostCounterEntity;
import org.junit.jupiter.api.Test;

import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

class GuestReelRankScoreTest {

    private static final Instant NOW = Instant.parse("2026-12-20T12:00:00Z");

    private static PostCounterEntity c(long r, long cm, long v) {
        return PostCounterEntity.builder().reactionCount(r).commentCount(cm).viewCount(v).build();
    }

    @Test
    void formulaIsReactionsTimesThreePlusCommentsTimesTwoPlusViewsPlusOneDecayedBy48Hours() {
        assertThat(GuestReelRankJob.score(c(10, 5, 100), NOW, NOW)).isCloseTo(10 * 3 + 5 * 2 + 100 + 1, within(1e-9));
        double twoDays = GuestReelRankJob.score(c(10, 5, 100), NOW.minusSeconds(48 * 3600), NOW);
        assertThat(twoDays).isCloseTo(141 * Math.exp(-1), within(1e-9));
    }

    @Test
    void missingCountersScoreAsOneAndNewerBeatsOlderAtEqualEngagement() {
        assertThat(GuestReelRankJob.score(null, NOW, NOW)).isCloseTo(1.0, within(1e-9));
        assertThat(GuestReelRankJob.score(c(1, 0, 0), NOW.minusSeconds(3600), NOW))
                .isGreaterThan(GuestReelRankJob.score(c(1, 0, 0), NOW.minusSeconds(7200), NOW));
    }
}
