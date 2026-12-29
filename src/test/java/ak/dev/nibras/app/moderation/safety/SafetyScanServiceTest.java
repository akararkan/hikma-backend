package ak.dev.nibras.app.moderation.safety;

import ak.dev.nibras.app.moderation.client.InferenceUnavailableException;
import ak.dev.nibras.app.moderation.image.ImageUnscorableException;
import ak.dev.nibras.app.moderation.safety.MediaModerationStore.Row;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.OffsetDateTime;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * The worker's decision path with every collaborator mocked — scripted scores, no model, no image of any kind
 * (spec §11.1). The invariant under test, again and again: <b>a failure is never an approval</b>.
 */
class SafetyScanServiceTest {

    private static final byte[] BYTES = "safe-synthetic-bytes".getBytes();
    private final UUID id = UUID.randomUUID();

    ShieldGemmaProperties props;
    FusionProperties fusion;
    ShieldGemmaClient sg2;
    FirstModelClassifier first;
    MediaModerationStore store;
    SafetyMediaSource source;
    FrameExtractor extractor;
    SafetyReviewService review;
    MediaHoldService holds;
    SafetyScanService svc;

    @BeforeEach
    void setUp() {
        props = new ShieldGemmaProperties();
        props.setEnabled(true);
        props.setApiKey("k");
        props.setMode(SafetyMode.FULL);
        fusion = new FusionProperties();
        sg2 = mock(ShieldGemmaClient.class);
        first = mock(FirstModelClassifier.class);
        store = mock(MediaModerationStore.class);
        source = mock(SafetyMediaSource.class);
        extractor = mock(FrameExtractor.class);
        review = mock(SafetyReviewService.class);
        holds = mock(MediaHoldService.class);
        when(first.modelVersion()).thenReturn("scorer-v1");
        when(first.categories()).thenReturn(Set.of(Category.SEXUAL));
        when(sg2.identity()).thenReturn(new ShieldGemmaClient.Identity("google/shieldgemma-2-4b-it", "rev1", "hash1"));
        when(source.loadImage(id)).thenReturn(BYTES);
        when(review.fileCase(any(), any(), any(), any(), any(), any(), any())).thenReturn(UUID.randomUUID());
        rebuild();
    }

    void rebuild() {
        svc = new SafetyScanService(props, fusion, sg2, first, store, source, extractor, review, holds, new SimpleMeterRegistry(), new ObjectMapper());
    }

    Row row(String surface, Double firstScore, OffsetDateTime scannedAt) {
        return new Row(id, UUID.randomUUID(), surface, "IMAGE", props.getMode().name(), props.getMode().enforcing(), false, false,
                "PENDING", firstScore, null, null, null, null, List.of(), null, List.of(), null, 0, null, 1,
                OffsetDateTime.now(), OffsetDateTime.now(), scannedAt, null, null);
    }

    static ClassifierResult sg(double sexual, double dangerous, double violence) {
        Map<Category, Double> m = new EnumMap<>(Category.class);
        m.put(Category.SEXUAL, sexual); m.put(Category.DANGEROUS, dangerous); m.put(Category.VIOLENCE, violence);
        return new ClassifierResult("google/shieldgemma-2-4b-it", "rev1", "hash1", m, 40, Map.of());
    }

    SafetyScanMessage msg() { return new SafetyScanMessage(id, 1, false); }

    String capturedState() {
        ArgumentCaptor<String> st = ArgumentCaptor.forClass(String.class);
        verify(store).markScanned(eq(id), st.capture(), any(), any(), any(), any(), anyBoolean());
        return st.getValue();
    }

    // ── happy paths ──────────────────────────────────────────────────────

    @Test
    void cleanImageIsApprovedAndNoCaseIsFiled() {
        when(store.find(id)).thenReturn(Optional.of(row("post-media", 0.02, null)));
        when(sg2.classifyImage(any(), any())).thenReturn(sg(0.03, 0.02, 0.01));
        assertEquals(SafetyScanService.Result.DONE, svc.scan(msg()));
        assertEquals("APPROVED", capturedState());
        verify(review, never()).fileCase(any(), any(), any(), any(), any(), any(), any());
        verify(holds).invalidate(id);
        verify(store).replaceResults(eq(id), eq(ShieldGemmaClient.NAME), argThat(l -> l.size() == 3 && l.stream().allMatch(r -> r.modelName().equals(ShieldGemmaClient.NAME))));
    }

    @Test
    void agreedVeryHighIsAutoRejectedAndFiledForHumanConfirmation() {
        when(store.find(id)).thenReturn(Optional.of(row("avatar", 0.95, null)));
        when(sg2.classifyImage(any(), any())).thenReturn(sg(0.97, 0.01, 0.01));
        svc.scan(msg());
        assertEquals("REJECTED", capturedState());
        verify(review).fileCase(eq(id), any(), any(), argThat(d -> d.outcome() == Outcome.REJECTED), any(), eq(0.95), any());
    }

    @Test
    void violenceNeedsAHumanAndIsHeldNotRejected() {
        when(store.find(id)).thenReturn(Optional.of(row("post-media", 0.02, null)));
        when(sg2.classifyImage(any(), any())).thenReturn(sg(0.02, 0.02, 0.97));
        svc.scan(msg());
        assertEquals("HELD", capturedState());
        verify(review).fileCase(eq(id), any(), any(), argThat(d -> d.outcome() == Outcome.REVIEW_REQUIRED
                && d.priority() == ReviewPriority.TOP && d.triggered().equals(List.of(Category.VIOLENCE))), any(), any(), any());
    }

    // ── SHADOW never affects anything ───────────────────────────────────

    @Test
    void shadowStoresTheWouldBeDecisionButHidesNothingAndFilesNothing() {
        props.setMode(SafetyMode.SHADOW);
        rebuild();
        when(store.find(id)).thenReturn(Optional.of(row("avatar", 0.95, null)));
        when(sg2.classifyImage(any(), any())).thenReturn(sg(0.97, 0.01, 0.01));
        svc.scan(msg());
        ArgumentCaptor<Boolean> enforcing = ArgumentCaptor.forClass(Boolean.class);
        verify(store).markScanned(eq(id), eq("REJECTED"), any(), any(), isNull(), any(), enforcing.capture());
        assertFalse(enforcing.getValue(), "SHADOW rows are never enforcing, so the proxy cannot hide them");
        verify(review, never()).fileCase(any(), any(), any(), any(), any(), any(), any());
    }

    // ── failure paths: NOTHING is approved ──────────────────────────────

    @Test
    void secondModelDownUnderHoldRetriesAndDecidesNothing() {
        when(store.find(id)).thenReturn(Optional.of(row("avatar", 0.02, null)));
        when(sg2.classifyImage(any(), any())).thenThrow(new ShieldGemmaUnavailableException("down", 9));
        SafetyRetryException e = assertThrows(SafetyRetryException.class, () -> svc.scan(msg()));
        assertEquals(9, e.retryAfterSeconds());
        verify(store).bumpAttempts(eq(id), any());
        verify(store, never()).markScanned(any(), any(), any(), any(), any(), any(), anyBoolean());
    }

    @Test
    void openNsfwOnlyNeverApprovesAnItemThatRequiredTheSecondOpinion() {
        props.setDegradedMode(DegradedMode.OPENNSFW_ONLY);
        rebuild();
        when(store.find(id)).thenReturn(Optional.of(row("avatar", 0.02, null)));      // first model says clean
        when(sg2.classifyImage(any(), any())).thenThrow(new ShieldGemmaUnavailableException("down", 0));
        svc.scan(msg());
        assertEquals("HELD", capturedState());
        verify(review).fileCase(eq(id), any(), any(), argThat(d -> d.ruleFired().equals("SG2_REQUIRED_UNAVAILABLE")), any(), any(), any());
    }

    @Test
    void openNsfwOnlyMayDecideOnTheFirstModelWhereTheSecondWasNotRequired() {
        props.setDegradedMode(DegradedMode.OPENNSFW_ONLY);
        rebuild();
        when(store.find(id)).thenReturn(Optional.of(row("post-media", 0.02, null)));
        when(sg2.classifyImage(any(), any())).thenThrow(new ShieldGemmaUnavailableException("down", 0));
        svc.scan(msg());
        assertEquals("APPROVED", capturedState());   // plan did not mark it as requiring ShieldGemma (documented owner trade-off)
    }

    @Test
    void anUnreadableFileIsReviewedNotApproved() {
        when(store.find(id)).thenReturn(Optional.of(row("post-media", 0.02, null)));
        when(sg2.classifyImage(any(), any())).thenThrow(new ImageUnscorableException("corrupt"));
        svc.scan(msg());
        assertEquals("HELD", capturedState());
    }

    @Test
    void theFirstModelBeingDownIsNeverAnApprovalEvenIfTheSecondIsClean() {
        when(store.find(id)).thenReturn(Optional.of(row("post-media", null, null)));
        when(first.classifyImage(any(), any())).thenThrow(new InferenceUnavailableException("scorer down"));
        when(sg2.classifyImage(any(), any())).thenReturn(sg(0.0, 0.0, 0.0));
        svc.scan(msg());
        assertEquals("HELD", capturedState());
    }

    @Test
    void aSourceThatIsNotReadyRetriesAndLeavesTheStateAlone() {
        when(store.find(id)).thenReturn(Optional.of(row("post-media", 0.02, null)));
        when(source.loadImage(id)).thenThrow(new SourceNotReadyException("no rendition yet"));
        assertThrows(SafetyRetryException.class, () -> svc.scan(msg()));
        verify(store, never()).markScanned(any(), any(), any(), any(), any(), any(), anyBoolean());
        verifyNoInteractions(sg2);
    }

    @Test
    void exhaustedRetriesHideAndEscalateWhenEnforcing() {
        when(store.find(id)).thenReturn(Optional.of(row("avatar", 0.02, null)));
        svc.onExhausted(id, "ShieldGemmaUnavailableException");
        verify(store).markScanned(eq(id), eq("HELD"), argThat(d -> d.ruleFired().equals("SCAN_EXHAUSTED")), any(), any(), any(), eq(true));
        verify(review).fileCase(eq(id), any(), any(), any(), isNull(), any(), any());
    }

    @Test
    void exhaustedRetriesOnlyRecordTheErrorInShadow() {
        props.setMode(SafetyMode.SHADOW);
        rebuild();
        when(store.find(id)).thenReturn(Optional.of(row("avatar", 0.02, null)));
        svc.onExhausted(id, "x");
        verify(store, never()).markScanned(any(), any(), any(), any(), any(), any(), anyBoolean());
        verify(review, never()).fileCase(any(), any(), any(), any(), any(), any(), any());
    }

    // ── idempotency, cache, inert ───────────────────────────────────────

    @Test
    void duplicateDeliveryIsSkippedUnlessItIsARecheck() {
        when(store.find(id)).thenReturn(Optional.of(row("post-media", 0.02, OffsetDateTime.now())));
        assertEquals(SafetyScanService.Result.SKIPPED, svc.scan(msg()));
        verifyNoInteractions(sg2, source);
        when(first.classifyImage(any(), any())).thenReturn(new ClassifierResult("image-scorer", "v", null, Map.of(Category.SEXUAL, 0.02), 5, Map.of()));
        when(sg2.classifyImage(any(), any())).thenReturn(sg(0.01, 0.01, 0.01));
        assertEquals(SafetyScanService.Result.DONE, svc.scan(new SafetyScanMessage(id, 1, true)));
    }

    @Test
    void unknownAssetsAndAnInactiveLayerAreSkipped() {
        when(store.find(id)).thenReturn(Optional.empty());
        assertEquals(SafetyScanService.Result.SKIPPED, svc.scan(msg()));
        props.setEnabled(false);
        props.setMode(SafetyMode.SHADOW);
        rebuild();
        assertEquals(SafetyScanService.Result.SKIPPED, svc.scan(msg()));
        verifyNoInteractions(source, sg2);
    }

    @Test
    void aCachedResultForTheSameBytesRevisionAndPolicySkipsTheModel() {
        when(store.find(id)).thenReturn(Optional.of(row("post-media", 0.02, null)));
        Map<Category, Double> cached = new EnumMap<>(Category.class);
        cached.put(Category.SEXUAL, 0.01); cached.put(Category.DANGEROUS, 0.01); cached.put(Category.VIOLENCE, 0.01);
        when(sg2.identity()).thenReturn(new ShieldGemmaClient.Identity("m", "rev1", "hash1"));
        when(store.cachedScores(eq(ImageInput.sha256Hex(BYTES)), anyString(), eq("rev1"), eq("hash1"), anyInt())).thenReturn(Optional.of(cached));
        svc.scan(msg());
        verify(sg2, never()).classifyImage(any(), any());
        assertEquals("APPROVED", capturedState());
    }

    // ── re-evaluation without the model ─────────────────────────────────

    @Test
    void reevaluationUsesStoredScoresOnlyAndNeverCallsAModel() {
        when(store.find(id)).thenReturn(Optional.of(row("post-media", 0.9, OffsetDateTime.now())));
        when(store.results(id)).thenReturn(List.of(
                new MediaModerationStore.ResultRow("image-scorer", "v", null, Category.SEXUAL, 0.9, null, "x", null, 5),
                new MediaModerationStore.ResultRow(ShieldGemmaClient.NAME, "rev1", "hash1", Category.SEXUAL, 0.95, null, "x", null, 5),
                new MediaModerationStore.ResultRow(ShieldGemmaClient.NAME, "rev1", "hash1", Category.DANGEROUS, 0.01, null, "x", null, 5),
                new MediaModerationStore.ResultRow(ShieldGemmaClient.NAME, "rev1", "hash1", Category.VIOLENCE, 0.01, null, "x", null, 5)));
        SafetyScanService.Reevaluation r = svc.reevaluate(id);
        assertTrue(r.applied());
        assertEquals(Outcome.REJECTED, r.decision().outcome());
        verifyNoInteractions(sg2, source);
        verify(first, never()).classifyImage(any(), any());
    }

    @Test
    void aHumanDecisionIsNeverOverriddenByReevaluation() {
        Row human = new Row(id, null, "post-media", "IMAGE", "FULL", true, false, false, "APPROVED", 0.9, null, 1, null, true,
                List.of(), null, List.of(), null, 0, null, 3, OffsetDateTime.now(), OffsetDateTime.now(), OffsetDateTime.now(),
                OffsetDateTime.now(), "moderator-ali");
        when(store.find(id)).thenReturn(Optional.of(human));
        when(store.results(id)).thenReturn(List.of(
                new MediaModerationStore.ResultRow(ShieldGemmaClient.NAME, "rev1", "hash1", Category.VIOLENCE, 0.99, null, "x", null, 5),
                new MediaModerationStore.ResultRow(ShieldGemmaClient.NAME, "rev1", "hash1", Category.SEXUAL, 0.1, null, "x", null, 5),
                new MediaModerationStore.ResultRow(ShieldGemmaClient.NAME, "rev1", "hash1", Category.DANGEROUS, 0.1, null, "x", null, 5)));
        SafetyScanService.Reevaluation r = svc.reevaluate(id);
        assertFalse(r.applied());
        verify(store, never()).markScanned(any(), any(), any(), any(), any(), any(), anyBoolean());
    }
}
