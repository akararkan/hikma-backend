package ak.dev.nibras.app.moderation.safety;

import ak.dev.nibras.app.audit.service.AuditLogService;
import ak.dev.nibras.app.common.exception.BadRequestException;
import ak.dev.nibras.app.common.exception.ConflictException;
import ak.dev.nibras.app.common.exception.ResourceNotFoundException;
import ak.dev.nibras.app.media.event.MediaEventPublisher;
import ak.dev.nibras.app.moderation.client.InferenceUnavailableException;
import ak.dev.nibras.app.moderation.entity.ModerationCase;
import ak.dev.nibras.app.moderation.enums.ModeratedEntityType;
import ak.dev.nibras.app.moderation.enums.ModerationStatus;
import ak.dev.nibras.app.moderation.image.ImageModerationClient;
import ak.dev.nibras.app.moderation.image.ImageScoreResult;
import ak.dev.nibras.app.moderation.image.MediaImageModerationApplier;
import ak.dev.nibras.app.moderation.repository.ModerationCaseRepository;
import ak.dev.nibras.app.moderation.repository.ModerationCaseStore;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.security.access.prepost.PreAuthorize;

import java.time.Duration;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Admin authorization / labels / optimistic locking, the review-queue bridge, the human-decision hook, and the first-model adapter. */
class SafetyAdminAndReviewTest {

    final UUID id = UUID.randomUUID();

    private SafetyAdminController controller(MediaModerationStore store, AuditLogService audit) {
        return new SafetyAdminController(store, mock(SafetyScanService.class), mock(SafetyIntake.class), mock(ShieldGemmaClient.class),
                new ShieldGemmaProperties(), new FusionProperties(), mock(MediaHoldService.class), audit, new ObjectMapper(), new SimpleMeterRegistry());
    }

    // ── authorization ────────────────────────────────────────────────────

    @Test
    void theWholeAdminSurfaceIsAdminOnly() {
        PreAuthorize pa = SafetyAdminController.class.getAnnotation(PreAuthorize.class);
        assertNotNull(pa);
        assertEquals("hasRole('ADMIN')", pa.value(), "per-model scores must not reach moderators or analysts");
        for (var m : SafetyAdminController.class.getDeclaredMethods()) {
            PreAuthorize weaker = m.getAnnotation(PreAuthorize.class);
            assertNull(weaker, m.getName() + " must not loosen the class-level rule");
        }
    }

    // ── labels + optimistic locking ─────────────────────────────────────

    @Test
    void labelsAreValidatedLockedAndAudited() {
        MediaModerationStore store = mock(MediaModerationStore.class);
        AuditLogService audit = mock(AuditLogService.class);
        MediaModerationStore.Row row = mock(MediaModerationStore.Row.class);
        when(row.revision()).thenReturn(4);
        when(store.find(id)).thenReturn(Optional.of(row));
        SafetyAdminController c = controller(store, audit);

        var req = new SafetyAdminController.LabelRequest(4, List.of(new SafetyAdminController.CategoryLabel(Category.SEXUAL, "confirmed"),
                new SafetyAdminController.CategoryLabel(Category.VIOLENCE, "FALSE_POSITIVE")));
        when(store.updateLabels(eq(id), eq(4), any())).thenReturn(true);
        assertEquals(200, c.labels(id, req, null).getStatusCode().value());
        verify(store).updateLabels(id, 4, List.of("SEXUAL:CONFIRMED", "VIOLENCE:FALSE_POSITIVE"));
        verify(audit).record(any(), any(), any(), eq("MEDIA_MODERATION"), eq(id), contains("review labels"));

        when(store.updateLabels(eq(id), eq(4), any())).thenReturn(false);
        assertThrows(ConflictException.class, () -> c.labels(id, req, null), "a stale revision must be rejected");
        assertThrows(BadRequestException.class, () -> c.labels(id, new SafetyAdminController.LabelRequest(4,
                List.of(new SafetyAdminController.CategoryLabel(Category.SEXUAL, "maybe"))), null));
        when(store.find(id)).thenReturn(Optional.empty());
        assertThrows(ResourceNotFoundException.class, () -> c.labels(id, req, null));
    }

    // ── review bridge ────────────────────────────────────────────────────

    @Test
    void anOpenCaseIsReusedNotDuplicated() {
        ModerationCaseStore caseStore = mock(ModerationCaseStore.class);
        ModerationCaseRepository repo = mock(ModerationCaseRepository.class);
        UUID existing = UUID.randomUUID();
        ModerationCase open = ModerationCase.builder().id(existing).status(ModerationStatus.IN_REVIEW).entityType(ModeratedEntityType.MEDIA_IMAGE).build();
        when(repo.findFirstByEntityTypeAndEntityRefOrderByRevisionDesc(ModeratedEntityType.MEDIA_IMAGE, id.toString())).thenReturn(Optional.of(open));
        SafetyReviewService svc = new SafetyReviewService(caseStore, repo, mock(MediaModerationStore.class), mock(MediaHoldService.class), mock(AuditLogService.class));
        UUID got = svc.fileCase(id, UUID.randomUUID(), "ref", decision(), scores(), 0.9, "v1");
        assertEquals(existing, got);
        verify(caseStore, never()).save(any());
    }

    @Test
    void aNewCaseIsFiledInTheExistingQueueWithAllScoresAndColumnSafeCodes() {
        ModerationCaseStore caseStore = mock(ModerationCaseStore.class);
        ModerationCaseRepository repo = mock(ModerationCaseRepository.class);
        when(repo.findFirstByEntityTypeAndEntityRefOrderByRevisionDesc(any(), any())).thenReturn(Optional.empty());
        when(caseStore.save(any())).thenAnswer(inv -> { ModerationCase c = inv.getArgument(0); c.setId(UUID.randomUUID()); return c; });
        SafetyReviewService svc = new SafetyReviewService(caseStore, repo, mock(MediaModerationStore.class), mock(MediaHoldService.class), mock(AuditLogService.class));
        svc.fileCase(id, UUID.randomUUID(), "ref", decision(), scores(), 0.9, "x".repeat(200));
        var cap = org.mockito.ArgumentCaptor.forClass(ModerationCase.class);
        verify(caseStore).save(cap.capture());
        ModerationCase c = cap.getValue();
        assertEquals(ModeratedEntityType.MEDIA_IMAGE, c.getEntityType());
        assertEquals(ModerationStatus.IN_REVIEW, c.getStatus());
        assertEquals(id.toString(), c.getEntityRef());
        assertTrue(c.getReasonCode().length() <= 40);
        assertTrue(c.getModelVersion().length() <= 80);
        assertTrue(c.getFields().get(0).getScoresJson().contains("sg2.violence"));
        assertTrue(c.getFields().get(0).getScoresJson().contains("first.sexual"));
    }

    @Test
    void humanDecisionsUpdateTheHoldAndNeverThrowIntoTheDecisionPath() {
        MediaModerationStore store = mock(MediaModerationStore.class);
        MediaHoldService holds = mock(MediaHoldService.class);
        AuditLogService audit = mock(AuditLogService.class);
        SafetyReviewService svc = new SafetyReviewService(mock(ModerationCaseStore.class), mock(ModerationCaseRepository.class), store, holds, audit);
        when(store.setState(id, "APPROVED", "mod-1")).thenReturn(true);
        svc.onHumanDecision(id, true, "mod-1");
        verify(holds).invalidate(id);
        verify(audit).record(any(), eq("mod-1"), any(), anyString(), eq(id), contains("APPROVED"));
        when(store.setState(any(), any(), any())).thenThrow(new RuntimeException("db"));
        assertDoesNotThrow(() -> svc.onHumanDecision(id, false, "mod-1"));
    }

    @Test
    void theExistingApplierForwardsApproveAndRejectToTheSecondOpinionState() {
        SafetyReviewService review = mock(SafetyReviewService.class);
        MediaEventPublisher events = mock(MediaEventPublisher.class);
        MediaImageModerationApplier applier = new MediaImageModerationApplier(events, review);
        ModerationCase c = ModerationCase.builder().entityRef(id.toString()).decidedBy("mod-2").build();
        applier.onApproved(c);
        verify(review).onHumanDecision(id, true, "mod-2");
        verify(events, never()).publishDeleteAsset(any());
        applier.onRejected(c);
        verify(review).onHumanDecision(id, false, "mod-2");
        verify(events).publishDeleteAsset(id);
        // a non-UUID reference must not blow up
        assertDoesNotThrow(() -> applier.onApproved(ModerationCase.builder().entityRef("nope").build()));
    }

    // ── first-model adapter ──────────────────────────────────────────────

    @Test
    void theExistingScorerIsExposedAsTheSexualCategoryWithoutChangingItsBehaviour() {
        ImageModerationClient client = mock(ImageModerationClient.class);
        when(client.score(any(), any(Duration.class))).thenReturn(new ImageScoreResult(0.83, 0.17, "falconsai-v3", 12.0));
        FirstModelClassifier f = new FirstModelClassifier(client);
        ClassifierResult r = f.classifyImage(ImageInput.of("x".getBytes(), "x"), Set.of(Category.SEXUAL));
        assertEquals(Set.of(Category.SEXUAL), r.scores().keySet());
        assertEquals(0.83, r.scores().get(Category.SEXUAL), 1e-9);
        assertEquals("falconsai-v3", r.modelVersion());
        assertEquals("image-scorer", r.modelName());
        assertNull(r.policyHash());
        assertEquals(Set.of(Category.SEXUAL), f.categories());
        when(client.score(any(), any(Duration.class))).thenThrow(new InferenceUnavailableException("down"));
        assertThrows(InferenceUnavailableException.class, () -> f.classifyImage(ImageInput.of("x".getBytes(), "x"), Set.of(Category.SEXUAL)),
                "unavailability propagates — it is never converted into a score");
    }

    private static FusionDecision decision() {
        Map<Category, Double> s = scores();
        return FusionPolicyEvaluator.evaluate(FusionInput.image("post-media", 0.2, s, false), FusionConfig.defaults());
    }

    private static Map<Category, Double> scores() {
        Map<Category, Double> m = new EnumMap<>(Category.class);
        m.put(Category.SEXUAL, 0.1); m.put(Category.DANGEROUS, 0.1); m.put(Category.VIOLENCE, 0.97);
        return m;
    }
}
