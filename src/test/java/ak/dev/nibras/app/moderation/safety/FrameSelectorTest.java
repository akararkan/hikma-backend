package ak.dev.nibras.app.moderation.safety;

import ak.dev.nibras.app.moderation.safety.FrameSelector.Pick;
import ak.dev.nibras.app.moderation.safety.FrameSelector.Reason;
import ak.dev.nibras.app.moderation.safety.FrameSelector.Sample;
import ak.dev.nibras.app.moderation.safety.VideoAggregator.FrameScores;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** Spec §7: coverage + peak + boundary selection, the frame cap, and sustained-vs-spike aggregation. */
class FrameSelectorTest {

    private static ShieldGemmaProperties.Video cfg() { return new ShieldGemmaProperties.Video(); }

    private static long count(List<Pick> p, Reason r) { return p.stream().filter(x -> x.reason() == r).count(); }

    @Test
    void shortVideoGetsBoundaryAndCoverageFrames() {
        List<Pick> p = FrameSelector.select(10_000, List.of(), null, List.of(), cfg(), 0.2);
        assertEquals(Reason.BOUNDARY_FIRST, p.get(0).reason());
        assertEquals(0, p.get(0).tMs());
        assertTrue(count(p, Reason.COVERAGE) >= 3);
        assertTrue(p.stream().allMatch(x -> x.tMs() >= 0 && x.tMs() < 10_000));
        assertEquals(p.stream().map(Pick::tMs).sorted().toList(), p.stream().map(Pick::tMs).toList(), "sorted by time");
    }

    @Test
    void neverExceedsTheFrameCapAndKeepsCoverageSpreadOutNotTruncated() {
        ShieldGemmaProperties.Video c = cfg();
        c.setMaxFrames(12);
        List<Pick> p = FrameSelector.select(600_000, List.of(), null, List.of(), c, 0.2);   // 10 minutes → 200 coverage slots
        assertEquals(12, p.size());
        long last = p.get(p.size() - 1).tMs();
        assertTrue(last > 450_000, "coverage must reach the end of the video, was " + last);
    }

    @Test
    void peaksOfTheMostSuspiciousSegmentsAreKept() {
        List<Sample> series = List.of(new Sample(1_000, 0.05), new Sample(20_000, 0.7), new Sample(21_000, 0.9),
                new Sample(22_000, 0.6), new Sample(50_000, 0.4), new Sample(80_000, 0.05));
        List<Pick> p = FrameSelector.select(90_000, series, null, List.of(), cfg(), 0.2);
        assertEquals(2, count(p, Reason.PEAK));          // two segments above 0.2: {20–22 s}, {50 s}
        assertTrue(p.stream().anyMatch(x -> x.reason() == Reason.PEAK && x.tMs() == 21_000));
        assertTrue(p.stream().anyMatch(x -> x.reason() == Reason.PEAK && x.tMs() == 50_000));
    }

    @Test
    void boundaryAndPeakFramesSurviveATightCap() {
        ShieldGemmaProperties.Video c = cfg();
        c.setMaxFrames(4);
        List<Sample> series = List.of(new Sample(33_000, 0.95));
        List<Pick> p = FrameSelector.select(120_000, series, 500L, List.of(), c, 0.2);
        assertEquals(4, p.size());
        assertTrue(p.stream().anyMatch(x -> x.reason() == Reason.BOUNDARY_FIRST));
        assertTrue(p.stream().anyMatch(x -> x.reason() == Reason.POSTER));
        assertTrue(p.stream().anyMatch(x -> x.reason() == Reason.PEAK && x.tMs() == 33_000));
    }

    @Test
    void closeFramesAreDeduplicated() {
        List<Pick> p = FrameSelector.select(10_000, List.of(new Sample(1_600, 0.9)), 100L, List.of(), cfg(), 0.2);
        for (int i = 1; i < p.size(); i++) assertTrue(p.get(i).tMs() - p.get(i - 1).tMs() >= 500, "frames closer than min-gap");
    }

    @Test
    void sceneChangesAreOptIn() {
        List<Long> scenes = List.of(7_000L, 12_000L);
        assertEquals(0, count(FrameSelector.select(30_000, List.of(), null, scenes, cfg(), 0.2), Reason.SCENE));
        ShieldGemmaProperties.Video c = cfg();
        c.setSceneChange(true);
        assertTrue(count(FrameSelector.select(30_000, List.of(), null, scenes, c, 0.2), Reason.SCENE) >= 1);
    }

    @Test
    void maxGapIsTheMinimumDetectableEventLength() {
        // 30 s fits the 16-frame cap at the 3 s interval: the longest unsampled stretch is about one interval
        List<Pick> p = FrameSelector.select(30_000, List.of(), null, List.of(), cfg(), 0.2);
        long gap = FrameSelector.maxGapMs(p, 30_000);
        assertTrue(gap <= 3_000 + 1_500, "gap " + gap);
        // 60 s needs 21 frames at that interval; the cap thins coverage evenly, so the gap grows to ~duration/cap
        List<Pick> longer = FrameSelector.select(60_000, List.of(), null, List.of(), cfg(), 0.2);
        assertEquals(16, longer.size());
        assertTrue(FrameSelector.maxGapMs(longer, 60_000) <= 2L * 60_000 / 16, "gap " + FrameSelector.maxGapMs(longer, 60_000));
        assertEquals(10_000, FrameSelector.maxGapMs(List.of(), 10_000));
    }

    @Test
    void degenerateDurationStillYieldsAFirstFrame() {
        assertEquals(1, FrameSelector.select(0, List.of(), null, List.of(), cfg(), 0.2).size());
    }

    // ── aggregation ──────────────────────────────────────────────────────

    private static FrameScores fs(long t, double sexual, double violence) {
        Map<Category, Double> m = new EnumMap<>(Category.class);
        m.put(Category.SEXUAL, sexual); m.put(Category.DANGEROUS, 0.01); m.put(Category.VIOLENCE, violence);
        return new FrameScores(t, m);
    }

    @Test
    void sustainedIsTheKthHighestAndPeakIsTheMax() {
        List<FrameScores> frames = List.of(fs(0, 0.1, 0.1), fs(3000, 0.2, 0.95), fs(6000, 0.3, 0.2), fs(9000, 0.1, 0.1));
        VideoAggregator.Aggregate a = VideoAggregator.aggregate(frames, 2);
        assertEquals(0.95, a.peak().get(Category.VIOLENCE), 1e-9);
        assertEquals(0.2, a.sustained().get(Category.VIOLENCE), 1e-9, "one spike is not sustained");
        VideoAggregator.Aggregate k1 = VideoAggregator.aggregate(frames, 1);
        assertEquals(0.95, k1.sustained().get(Category.VIOLENCE), 1e-9);
    }

    @Test
    void fewerFramesThanKUsesTheLowestAvailable() {
        VideoAggregator.Aggregate a = VideoAggregator.aggregate(List.of(fs(0, 0.9, 0.9)), 3);
        assertEquals(0.9, a.sustained().get(Category.SEXUAL), 1e-9);
        assertTrue(VideoAggregator.aggregate(List.of(), 2).sustained().isEmpty());
    }

    @Test
    void sustainedViolenceAcrossFramesReachesFusionAsHigh() {
        List<FrameScores> frames = new ArrayList<>();
        for (int i = 0; i < 5; i++) frames.add(fs(i * 3000L, 0.05, 0.9));
        VideoAggregator.Aggregate a = VideoAggregator.aggregate(frames, 2);
        FusionDecision d = FusionPolicyEvaluator.evaluate(new FusionInput("post-media", 0.05, a.sustained(), a.peak(), false, true), FusionConfig.defaults());
        assertEquals(Outcome.REVIEW_REQUIRED, d.outcome());
        assertEquals(ReviewPriority.TOP, d.priority());
    }
}
