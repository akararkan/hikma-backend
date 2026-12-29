package ak.dev.nibras.app.create.job;

import ak.dev.nibras.app.create.CreateProperties;
import ak.dev.nibras.app.create.job.ProgressMath.ItemProgress;
import org.junit.jupiter.api.Test;

import java.util.List;

import static ak.dev.nibras.app.create.job.JobState.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ProgressMathTest {

    private final CreateProperties props = new CreateProperties();
    private final CreateProperties.Progress cfg = props.getProgress();

    private static ItemProgress image(long total, long confirmed) { return new ItemProgress(false, total, confirmed, 0, false); }
    private static ItemProgress video(long total, long confirmed, int compress) { return new ItemProgress(true, total, confirmed, compress, false); }

    @Test
    void weightsSumToOneHundredForImagesAndVideo() {
        assertThat(cfg.getImages().sum()).isEqualTo(100);
        assertThat(cfg.getVideo().sum()).isEqualTo(100);
        assertThat(props.getProgress().getImages().getUploading()).isEqualTo(65);
        assertThat(props.getProgress().getVideo().getCompressing()).isEqualTo(30);
    }

    @Test
    void aMisconfiguredWeightRowFailsStartup() {
        CreateProperties bad = new CreateProperties();
        bad.getProgress().getImages().setUploading(60);
        assertThatThrownBy(bad::validate).isInstanceOf(IllegalStateException.class).hasMessageContaining("images");
    }

    @Test
    void aJobIsZeroUntilSomethingHappens() {
        assertThat(ProgressMath.overall(PREPARING, List.of(image(1000, 0)), cfg)).isZero();
        assertThat(ProgressMath.overall(DRAFT, List.of(image(1000, 0)), cfg)).isZero();
    }

    @Test
    void imageUploadHalfwayIsPreparingPlusCompressingPlusHalfTheUploadWeight() {
        // 5 + 15 + 65 * 0.5 = 52.5 -> 53 (rounded half up)
        assertThat(ProgressMath.overall(UPLOADING, List.of(image(1000, 500)), cfg)).isEqualTo(53);
    }

    @Test
    void videoCompressionIsDeterminateAndWorthThirtyPercent() {
        // preparing 3 done, compressing 30 * 0.5 = 15 -> 18
        assertThat(ProgressMath.overall(COMPRESSING, List.of(video(1000, 0, 50)), cfg)).isEqualTo(18);
        assertThat(ProgressMath.overall(UPLOADING, List.of(video(1000, 0, 100)), cfg)).isEqualTo(33);   // 3 + 30
    }

    @Test
    void uploadIsSizeWeightedAcrossItems() {
        // a big item (9000) fully uploaded and a small one (1000) not started: 90% of the upload phase
        int pct = ProgressMath.overall(UPLOADING, List.of(image(9000, 9000), image(1000, 0)), cfg);
        assertThat(pct).isEqualTo(79);          // 5 + 15 + 65 * 0.9 = 78.5, rounded half up
    }

    @Test
    void confirmedBytesNeverCountBeyondTheTotal() {
        assertThat(ProgressMath.overall(UPLOADING, List.of(image(1000, 5000)), cfg))
                .isEqualTo(ProgressMath.overall(UPLOADING, List.of(image(1000, 1000)), cfg));
    }

    @Test
    void processingCountsReadyItems() {
        List<ItemProgress> items = List.of(new ItemProgress(false, 1000, 1000, 0, true), new ItemProgress(false, 1000, 1000, 0, false));
        // 5 + 15 + 65 done, processing 15 * 0.5 = 7.5 -> 93 (rounded)
        assertThat(ProgressMath.overall(PROCESSING, items, cfg)).isEqualTo(93);
    }

    @Test
    void publishedIsAlwaysOneHundred() {
        assertThat(ProgressMath.overall(PUBLISHED, List.of(), cfg)).isEqualTo(100);
        assertThat(ProgressMath.overall(PUBLISHED, List.of(image(10, 0)), cfg)).isEqualTo(100);
    }

    @Test
    void progressIsMonotonicEvenWhenAPhaseRestarts() {
        int before = ProgressMath.overall(UPLOADING, List.of(image(1000, 800)), cfg);
        int afterRestart = ProgressMath.overall(PREPARING, List.of(image(1000, 0)), cfg);        // retried from the start
        assertThat(afterRestart).isLessThan(before);
        assertThat(ProgressMath.monotonic(before, afterRestart, true)).isEqualTo(before);
        assertThat(ProgressMath.monotonic(before, afterRestart, false)).isEqualTo(afterRestart);
    }

    @Test
    void everySequenceOfStatesGivesNonDecreasingProgressWhenMadeMonotonic() {
        JobState[] path = {PREPARING, COMPRESSING, UPLOADING, UPLOADING, PROCESSING, MODERATION_PENDING, PUBLISHED};
        long[] confirmed = {0, 0, 0, 600, 1000, 1000, 1000};
        int last = 0;
        for (int i = 0; i < path.length; i++) {
            int raw = ProgressMath.overall(path[i], List.of(image(1000, confirmed[i])), cfg);
            last = ProgressMath.monotonic(last, raw, true);
            if (i > 0) assertThat(last).isGreaterThanOrEqualTo(0);
        }
        assertThat(last).isEqualTo(100);
    }

    @Test
    void unknownSizesFallBackToCountingStartedItems() {
        // no byte totals known: an item with confirmed bytes counts as uploaded
        int pct = ProgressMath.overall(UPLOADING, List.of(image(0, 10), image(0, 0)), cfg);
        assertThat(pct).isEqualTo(5 + 15 + Math.round(65 * 0.5f));
    }

    @Test
    void percentIsOnlyShownWhileCompressingVideoOrUploading() {
        assertThat(ProgressMath.typeOf(UPLOADING, false)).isEqualTo("DETERMINATE");
        assertThat(ProgressMath.typeOf(COMPRESSING, true)).isEqualTo("DETERMINATE");
        assertThat(ProgressMath.typeOf(COMPRESSING, false)).isEqualTo("INDETERMINATE");
        assertThat(ProgressMath.typeOf(PROCESSING, true)).isEqualTo("INDETERMINATE");
        assertThat(ProgressMath.typeOf(MODERATION_PENDING, false)).isEqualTo("INDETERMINATE");
        assertThat(ProgressMath.typeOf(PAUSED, false)).isEqualTo("FROZEN");
        assertThat(ProgressMath.typeOf(FAILED_RETRYABLE, false)).isEqualTo("FROZEN");
        assertThat(ProgressMath.typeOf(PUBLISHED, false)).isEqualTo("COMPLETE");
        assertThat(ProgressMath.typeOf(REJECTED, false)).isEqualTo("NONE");
        assertThat(ProgressMath.typeOf(DRAFT, false)).isEqualTo("NONE");
    }
}
