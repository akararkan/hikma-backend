package ak.dev.nibras.app.moderation.safety;

import ak.dev.nibras.app.media.config.MediaProperties;
import ak.dev.nibras.app.media.service.FfmpegRunner;
import ak.dev.nibras.app.moderation.client.InferenceUnavailableException;
import ak.dev.nibras.app.moderation.safety.MediaModerationStore.Row;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * {@link SafetyScanService#evaluate} — the quarantine workflow's entry point: decide WITHOUT applying, and work when the
 * second model is not deployed (the first model is then the whole opinion, videos scanned densely with real ffmpeg on a
 * SYNTHETIC clip). Scripted scores; no real or harmful media anywhere.
 */
class SafetyEvaluateWorkflowTest {

    static FfmpegRunner runner;
    static boolean ffmpeg;
    static Path clip;

    @BeforeAll
    static void clip() throws IOException {
        runner = new FfmpegRunner(new MediaProperties());
        ffmpeg = runner.ffmpegAvailable() && runner.ffprobeAvailable();
        if (!ffmpeg) return;
        clip = Files.createTempFile("wf-eval-clip-", ".mp4");
        var r = runner.run(List.of(runner.ffmpegBin(), "-hide_banner", "-loglevel", "error", "-f", "lavfi",
                "-i", "testsrc=size=320x240:rate=10:duration=12", "-pix_fmt", "yuv420p", "-y", clip.toString()), 60);
        assertTrue(r.ok(), r.output());
    }

    final UUID id = UUID.randomUUID();
    ShieldGemmaProperties props;
    ShieldGemmaClient sg2;
    FirstModelClassifier first;
    MediaModerationStore store;
    SafetyMediaSource source;
    SafetyReviewService review;
    MediaHoldService holds;
    SafetyScanService svc;

    @BeforeEach
    void setUp() throws Exception {
        props = new ShieldGemmaProperties();          // the second model is NOT deployed: enabled=false (the default)
        assertFalse(props.active());
        props.getVideo().setMaxFrames(6);
        props.getVideo().setFrameMaxDim(160);
        sg2 = mock(ShieldGemmaClient.class);
        first = mock(FirstModelClassifier.class);
        store = mock(MediaModerationStore.class);
        source = mock(SafetyMediaSource.class);
        review = mock(SafetyReviewService.class);
        holds = mock(MediaHoldService.class);
        when(first.modelVersion()).thenReturn("scorer-v1");
        when(first.categories()).thenReturn(Set.of(Category.SEXUAL));
        when(source.loadImage(id)).thenReturn("synthetic".getBytes());
        when(source.downloadVideo(eq(id), any())).thenAnswer(inv -> Files.copy(clip, ((Path) inv.getArgument(1)).resolve("video.bin")));
        svc = new SafetyScanService(props, new FusionProperties(), sg2, first, store, source, new FrameExtractor(runner), review, holds,
                new SimpleMeterRegistry(), new ObjectMapper());
    }

    void score(double s) throws Exception {
        when(first.classifyImage(any(), any())).thenReturn(new ClassifierResult("image-scorer", "scorer-v1", null, Map.of(Category.SEXUAL, s), 3, Map.of()));
    }

    Row row(String kind, Double firstScore) {
        return new Row(id, UUID.randomUUID(), "post-media", kind, "WF_ENFORCE", true, true, false, "PENDING", firstScore, null, null, null, null,
                List.of(), null, List.of(), null, 0, null, 1, OffsetDateTime.now(), OffsetDateTime.now(), null, null, null);
    }

    @Test
    void anImageIsDecidedByTheFirstModelAloneAndNothingIsApplied() throws Exception {
        score(0.03);
        var o = svc.evaluate(row("IMAGE", null), false);
        assertEquals(Outcome.APPROVED, o.decision().outcome());
        assertFalse(o.firstModelFailed());
        assertFalse(o.plan().runSg2(), "no second model is called");
        verifyNoInteractions(sg2);
        verify(store, never()).markScanned(any(), any(), any(), any(), any(), any(), anyBoolean());   // evaluate() applies nothing
        verifyNoInteractions(holds);
        verify(review, never()).fileCase(any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void aHighFirstScoreIsNotApprovedByTheFirstModelAlone() throws Exception {
        score(0.97);
        var o = svc.evaluate(row("IMAGE", null), false);
        assertNotEquals(Outcome.APPROVED, o.decision().outcome(), "a very high score never clears");
        assertEquals(0.97, o.firstScore(), 1e-9);
    }

    @Test
    void aFirstModelOutageIsReportedAsAFailureNotAsAVerdict() throws Exception {
        when(first.classifyImage(any(), any())).thenThrow(new InferenceUnavailableException("down"));
        var o = svc.evaluate(row("IMAGE", null), false);
        assertTrue(o.firstModelFailed(), "the workflow turns this into a retry → SCAN_FAILED, never into an approval");
        assertNull(o.firstScore());
        assertNotEquals(Outcome.APPROVED, o.decision().outcome());
    }

    @Test
    void aVideoIsScannedDenselyWithTheFirstModelAndStoresOnlyTimestampsAndScores() throws Exception {
        Assumptions.assumeTrue(ffmpeg, "ffmpeg not installed");
        score(0.04);
        var o = svc.evaluate(row("VIDEO", 0.04), false);
        assertEquals(Outcome.APPROVED, o.decision().outcome());
        assertEquals(Boolean.TRUE, o.coverage().get("firstModelOnly"));
        assertTrue(((Number) o.coverage().get("framesEvaluated")).intValue() >= 3, "more than the poster alone was looked at");
        assertEquals(Boolean.TRUE, o.coverage().get("complete"));
        assertTrue(((List<?>) o.coverage().get("timestampsMs")).size() >= 3);
        verify(first, atLeast(3)).classifyImage(any(), any());
        verifyNoInteractions(sg2);
        verify(store).replaceResults(eq(id), eq(FirstModelClassifier.NAME), argThat(l -> l.size() >= 3 && l.stream().allMatch(r -> r.frameTMs() != null)));
    }

    @Test
    void aVideoWithAHighFrameIsNotApproved() throws Exception {
        Assumptions.assumeTrue(ffmpeg, "ffmpeg not installed");
        when(first.classifyImage(any(), any())).thenReturn(
                new ClassifierResult("image-scorer", "scorer-v1", null, Map.of(Category.SEXUAL, 0.02), 3, Map.of()),
                new ClassifierResult("image-scorer", "scorer-v1", null, Map.of(Category.SEXUAL, 0.97), 3, Map.of()));   // later calls repeat the last
        var o = svc.evaluate(row("VIDEO", 0.02), false);
        assertNotEquals(Outcome.APPROVED, o.decision().outcome(), "one suspicious frame is enough to keep a video private");
    }

    @Test
    void aVideoWhoseFirstModelIsDownIsAFailure() throws Exception {
        Assumptions.assumeTrue(ffmpeg, "ffmpeg not installed");
        when(first.classifyImage(any(), any())).thenThrow(new InferenceUnavailableException("down"));
        var o = svc.evaluate(row("VIDEO", null), false);
        assertTrue(o.firstModelFailed());
        assertNotEquals(Outcome.APPROVED, o.decision().outcome());
    }
}
