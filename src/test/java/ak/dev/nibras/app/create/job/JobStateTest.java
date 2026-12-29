package ak.dev.nibras.app.create.job;

import org.junit.jupiter.api.Test;

import java.util.EnumSet;
import java.util.Map;
import java.util.Set;

import static ak.dev.nibras.app.create.job.JobState.*;
import static org.assertj.core.api.Assertions.assertThat;

/** Every allowed and every forbidden transition of spec section 5.3, against a table written independently of the implementation. */
class JobStateTest {

    /** The expected table, spelled out here on purpose (a typo in JobState would not be copied). */
    private static final Map<JobState, Set<JobState>> EXPECTED = Map.ofEntries(
            Map.entry(DRAFT, EnumSet.of(PREPARING, CANCELLED)),
            Map.entry(PREPARING, EnumSet.of(COMPRESSING, UPLOADING, PAUSED, FAILED_RETRYABLE, FAILED_FINAL, CANCELLED)),
            Map.entry(COMPRESSING, EnumSet.of(UPLOADING, PAUSED, FAILED_RETRYABLE, FAILED_FINAL, CANCELLED)),
            Map.entry(UPLOADING, EnumSet.of(PROCESSING, PAUSED, FAILED_RETRYABLE, FAILED_FINAL, CANCELLED)),
            Map.entry(PAUSED, EnumSet.of(PREPARING, COMPRESSING, UPLOADING, FAILED_RETRYABLE, CANCELLED)),
            Map.entry(PROCESSING, EnumSet.of(MODERATION_PENDING, PUBLISHED, FAILED_RETRYABLE, FAILED_FINAL, REJECTED, CANCELLED)),
            Map.entry(MODERATION_PENDING, EnumSet.of(PUBLISHED, REJECTED, FAILED_RETRYABLE, CANCELLED)),
            Map.entry(FAILED_RETRYABLE, EnumSet.of(PREPARING, UPLOADING, PROCESSING, FAILED_FINAL, CANCELLED)),
            Map.entry(FAILED_FINAL, EnumSet.of(CANCELLED)),
            Map.entry(REJECTED, EnumSet.of(CANCELLED)),
            Map.entry(PUBLISHED, EnumSet.noneOf(JobState.class)),
            Map.entry(CANCELLED, EnumSet.noneOf(JobState.class)));

    @Test
    void everyPairIsAllowedExactlyWhenTheTableSaysSo() {
        for (JobState from : JobState.values()) {
            for (JobState to : JobState.values()) {
                boolean expected = EXPECTED.get(from).contains(to);
                assertThat(from.canMoveTo(to)).as(from + " -> " + to).isEqualTo(expected);
            }
        }
    }

    @Test
    void thereAreTwelveStatesAndAllOfThemAreInTheTable() {
        assertThat(JobState.values()).hasSize(12);
        assertThat(EXPECTED.keySet()).containsExactlyInAnyOrder(JobState.values());
    }

    @Test
    void noStateMovesToItself() {
        for (JobState s : JobState.values()) assertThat(s.canMoveTo(s)).as(s.name()).isFalse();
    }

    @Test
    void terminalStatesAreFinal() {
        assertThat(PUBLISHED.terminal()).isTrue();
        assertThat(CANCELLED.terminal()).isTrue();
        for (JobState s : EnumSet.complementOf(EnumSet.of(PUBLISHED, CANCELLED))) assertThat(s.terminal()).as(s.name()).isFalse();
        assertThat(JobState.ALLOWED.get(PUBLISHED)).isEmpty();
    }

    @Test
    void aPublishedJobCanNeverBeCancelledOrFailed() {
        for (JobState to : JobState.values()) assertThat(PUBLISHED.canMoveTo(to)).isFalse();
    }

    @Test
    void failClosedPathsOnlyLeadAwayFromPublic() {
        // nothing becomes PUBLISHED except from PROCESSING or MODERATION_PENDING (the moments the target exists and is checked)
        for (JobState from : JobState.values()) {
            boolean ok = from.canMoveTo(PUBLISHED);
            assertThat(ok).as(from + " -> PUBLISHED").isEqualTo(from == PROCESSING || from == MODERATION_PENDING);
        }
    }

    @Test
    void labelsAreTheSpecKeys() {
        assertThat(DRAFT.label).isEqualTo("job.draft");
        assertThat(MODERATION_PENDING.label).isEqualTo("job.review");
        assertThat(FAILED_RETRYABLE.label).isEqualTo("job.failedRetry");
        assertThat(FAILED_FINAL.label).isEqualTo("job.failedFinal");
        assertThat(PUBLISHED.label).isEqualTo("job.published");
    }

    @Test
    void onlyThreeStatesAreClientPhases() {
        assertThat(EnumSet.allOf(JobState.class).stream().filter(JobState::clientPhase)).containsExactlyInAnyOrder(PREPARING, COMPRESSING, UPLOADING);
    }
}
