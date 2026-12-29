package ak.dev.nibras.app.moderation.safety;

import ak.dev.nibras.app.media.config.MediaProperties;
import ak.dev.nibras.app.media.service.FfmpegRunner;
import ak.dev.nibras.app.moderation.client.InferenceUnavailableException;
import ak.dev.nibras.app.moderation.safety.MediaModerationStore.Row;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * The video path end to end: a REAL ffmpeg extracts frames from a SYNTHETIC test-pattern clip, a REAL client talks to
 * a stub with the wrapper's contract, scores are scripted per frame. No harmful or real footage anywhere (spec §11.1).
 */
class SafetyVideoScanTest {

    static FfmpegRunner runner;
    static boolean ffmpeg;
    static Path clip;

    @BeforeAll
    static void clip(@TempDir Path dir) throws IOException {
        runner = new FfmpegRunner(new MediaProperties());
        ffmpeg = runner.ffmpegAvailable() && runner.ffprobeAvailable();
        if (!ffmpeg) return;
        clip = Files.createTempFile("safety-test-clip-", ".mp4");
        FfmpegRunner.RunResult r = runner.run(List.of(runner.ffmpegBin(), "-hide_banner", "-loglevel", "error", "-f", "lavfi",
                "-i", "testsrc=size=320x240:rate=10:duration=24", "-pix_fmt", "yuv420p", "-y", clip.toString()), 60);
        assertTrue(r.ok(), r.output());
    }

    StubShieldGemmaServer stub;
    ShieldGemmaProperties props;
    MediaModerationStore store;
    SafetyReviewService review;
    FirstModelClassifier first;
    SafetyMediaSource source;
    SafetyScanService svc;
    final UUID id = UUID.randomUUID();

    @BeforeEach
    void setUp() throws Exception {
        Assumptions.assumeTrue(ffmpeg, "ffmpeg not installed");
        stub = new StubShieldGemmaServer();
        props = new ShieldGemmaProperties();
        props.setEnabled(true);
        props.setApiKey("k");
        props.setMode(SafetyMode.FULL);
        props.setBaseUrl(stub.baseUrl);
        props.setMaxAttempts(1);
        props.getVideo().setMaxFrames(8);
        props.getVideo().setFrameMaxDim(160);
        ShieldGemmaClient client = new ShieldGemmaClient(props, new ObjectMapper());
        client.init();
        store = mock(MediaModerationStore.class);
        review = mock(SafetyReviewService.class);
        first = mock(FirstModelClassifier.class);
        source = mock(SafetyMediaSource.class);
        when(first.modelVersion()).thenReturn("scorer-v1");
        when(first.categories()).thenReturn(Set.of(Category.SEXUAL));
        when(first.classifyImage(any(), any())).thenReturn(new ClassifierResult("image-scorer", "scorer-v1", null, Map.of(Category.SEXUAL, 0.02), 3, Map.of()));
        when(source.downloadVideo(eq(id), any())).thenAnswer(inv -> Files.copy(clip, ((Path) inv.getArgument(1)).resolve("video.bin")));
        when(review.fileCase(any(), any(), any(), any(), any(), any(), any())).thenReturn(UUID.randomUUID());
        svc = new SafetyScanService(props, new FusionProperties(), client, first, store, source, new FrameExtractor(runner), review,
                mock(MediaHoldService.class), new SimpleMeterRegistry(), new ObjectMapper());
        when(store.find(id)).thenReturn(Optional.of(row("post-media")));
    }

    @AfterEach
    void tearDown() { if (stub != null) stub.close(); }

    Row row(String surface) {
        return new Row(id, UUID.randomUUID(), surface, "VIDEO", "FULL", true, false, false, "PENDING", 0.02, null, null, null, null,
                List.of(), null, List.of(), null, 0, null, 1, OffsetDateTime.now(), OffsetDateTime.now(), null, null, null);
    }

    String state() {
        ArgumentCaptor<String> st = ArgumentCaptor.forClass(String.class);
        verify(store).markScanned(eq(id), st.capture(), any(), any(), any(), any(), anyBoolean());
        return st.getValue();
    }

    @SuppressWarnings("unchecked")
    Map<String, Object> coverage() {
        ArgumentCaptor<Map<String, Object>> c = ArgumentCaptor.forClass(Map.class);
        verify(store).markScanned(eq(id), any(), any(), c.capture(), any(), any(), anyBoolean());
        return c.getValue();
    }

    long tempDirs() throws IOException {
        try (Stream<Path> s = Files.list(Path.of(System.getProperty("java.io.tmpdir")))) {
            return s.filter(p -> p.getFileName().toString().startsWith("safety-video-")).count();
        }
    }

    @Test
    void aCleanVideoIsScoredOnABoundedFrameSetApprovedAndLeavesNoFilesBehind() throws Exception {
        long before = tempDirs();
        stub.sequence = i -> new double[]{0.02, 0.01, 0.01};
        svc.scan(new SafetyScanMessage(id, 1, false));
        assertEquals("APPROVED", state());
        Map<String, Object> cov = coverage();
        int evaluated = (Integer) cov.get("framesEvaluated");
        assertTrue(evaluated >= 4 && evaluated <= 8, "bounded by max-frames, was " + evaluated);
        assertEquals(Boolean.TRUE, cov.get("complete"));
        assertTrue((Long) cov.get("minDetectableEventMs") > 0, "the limitation is quantified, not hidden");
        assertEquals(evaluated, ((List<?>) cov.get("timestampsMs")).size(), "timestamps are stored so reviewers can jump to them");
        assertEquals(before, tempDirs(), "extracted frames and the video copy must be deleted");
        ArgumentCaptor<List<MediaModerationStore.ResultRow>> rows = ArgumentCaptor.forClass(List.class);
        verify(store).replaceResults(eq(id), eq(ShieldGemmaClient.NAME), rows.capture());
        assertEquals(evaluated * 3, rows.getValue().size());
        assertTrue(rows.getValue().stream().allMatch(r -> r.frameTMs() != null && r.policyHash() != null));
    }

    @Test
    void aSingleHighFrameIsASpikeForReviewNotARejection() throws Exception {
        stub.sequence = i -> i == 2 ? new double[]{0.01, 0.01, 0.97} : new double[]{0.02, 0.01, 0.01};
        svc.scan(new SafetyScanMessage(id, 1, false));
        assertEquals("HELD", state());
        verify(review).fileCase(eq(id), any(), any(), argThat(d -> d.outcome() == Outcome.REVIEW_REQUIRED
                && d.reasons().stream().anyMatch(r -> r.contains("SG2_SINGLE_SPIKE"))), any(), any(), any());
    }

    @Test
    void sustainedViolenceAcrossFramesIsHighPriorityReviewAndNeverAutoRejected() throws Exception {
        stub.sequence = i -> new double[]{0.01, 0.01, i % 2 == 0 ? 0.95 : 0.9};
        svc.scan(new SafetyScanMessage(id, 1, false));
        assertEquals("HELD", state());
        verify(review).fileCase(eq(id), any(), any(), argThat(d -> d.priority() == ReviewPriority.TOP && d.outcome() == Outcome.REVIEW_REQUIRED), any(), any(), any());
    }

    @Test
    void anExhaustedTimeBudgetIsRecordedAndNeverApproves() throws Exception {
        props.getVideo().setTimeBudgetSec(0);
        svc.scan(new SafetyScanMessage(id, 1, false));
        assertEquals("HELD", state(), "no frame scored ⇒ no coverage ⇒ review, never approval by the first model alone");
        assertEquals(Boolean.FALSE, coverage().get("complete"));
    }

    @Test
    void theModelBeingDownUnderHoldRetriesAndStillCleansUp() throws Exception {
        long before = tempDirs();
        stub.forcedStatus = 503;
        assertThrows(SafetyRetryException.class, () -> svc.scan(new SafetyScanMessage(id, 1, false)));
        verify(store, never()).markScanned(any(), any(), any(), any(), any(), any(), anyBoolean());
        assertEquals(before, tempDirs());
    }

    @Test
    void aVideoNotYetPlayableIsRetried() throws Exception {
        when(source.downloadVideo(eq(id), any())).thenThrow(new SourceNotReadyException("ladder still processing"));
        assertThrows(SafetyRetryException.class, () -> svc.scan(new SafetyScanMessage(id, 1, false)));
    }

    @Test
    void anUnreadableContainerIsReviewedNotApproved() throws Exception {
        when(source.downloadVideo(eq(id), any())).thenAnswer(inv -> Files.write(((Path) inv.getArgument(1)).resolve("video.bin"), new byte[]{9, 9, 9}));
        svc.scan(new SafetyScanMessage(id, 1, false));
        assertEquals("HELD", state());
    }

    @Test
    void theFirstModelDownDuringTheDensePassStillScoresWithTheSecond() throws Exception {
        when(first.classifyImage(any(), any())).thenThrow(new InferenceUnavailableException("scorer down"));
        stub.sequence = i -> new double[]{0.01, 0.01, 0.01};
        svc.scan(new SafetyScanMessage(id, 1, false));
        // first score comes only from the upload gate's poster score (0.02, LOW): the decision is made with both opinions
        assertEquals("APPROVED", state());
    }
}
