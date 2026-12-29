package ak.dev.nibras.app.moderation.service;

import ak.dev.nibras.app.admin.moderation.ModerationRecorder;
import ak.dev.nibras.app.admin.moderation.PlatformKeywordService;
import ak.dev.nibras.app.common.exception.ContentRejectedException;
import ak.dev.nibras.app.moderation.ModerationProperties;
import ak.dev.nibras.app.moderation.client.InferenceUnavailableException;
import ak.dev.nibras.app.moderation.client.ModerationInferenceClient;
import ak.dev.nibras.app.moderation.engine.ModerationDecisionEngine;
import ak.dev.nibras.app.moderation.engine.ModerationSettingsService;
import ak.dev.nibras.app.moderation.engine.ModerationThresholds;
import ak.dev.nibras.app.moderation.entity.ModerationCase;
import ak.dev.nibras.app.moderation.entity.ModerationCaseField;
import ak.dev.nibras.app.moderation.enums.ModeratedEntityType;
import ak.dev.nibras.app.moderation.repository.ModerationCaseRepository;
import ak.dev.nibras.app.moderation.repository.ModerationCaseStore;
import ak.dev.nibras.app.moderation.text.service.TextModelRigAccess;
import ak.dev.nibras.app.moderation.worker.ModerationEventPublisher;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;

import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The seam: {@code ContentModerationService.submit} with text moderation v2 in each mode. Mocks for the old collaborators, the real v2 pipeline over
 * in-memory fakes. Proves that off/shadow leave the old pipeline alone, that enforce replaces it for the surface, that the text never reaches
 * {@code moderation_case_fields.text} in v2, and that a model outage cannot reach the old fail-closed path.
 */
class ContentModerationTextV2Test {

    private static final String TEXT = "this is an ordinary english sentence that people write every day in the comments";

    private final UUID author = UUID.randomUUID();
    private final ModerationCaseRepository cases = mock(ModerationCaseRepository.class);
    private final ModerationCaseStore store = mock(ModerationCaseStore.class);
    private final ModerationInferenceClient inference = mock(ModerationInferenceClient.class);
    private final ModerationSettingsService settings = mock(ModerationSettingsService.class);
    private final PlatformKeywordService keywords = mock(PlatformKeywordService.class);
    private final TextModelRigAccess v2 = new TextModelRigAccess();
    private ContentModerationService service;

    @BeforeEach
    void wire() {
        when(cases.findFirstByEntityTypeAndEntityRefOrderByRevisionDesc(any(), any())).thenReturn(Optional.empty());
        when(settings.enabled(any())).thenReturn(true);
        when(settings.holdCeiling(any())).thenReturn(Duration.ofMinutes(5));
        when(settings.inlineBudget(any())).thenReturn(Duration.ofSeconds(1));
        when(settings.thresholds(any())).thenReturn(new ModerationThresholds(java.util.Map.of()));
        when(settings.minScorableWords()).thenReturn(0);
        when(inference.scoreBatch(any(), any())).thenReturn(List.of());
        when(inference.currentModelVersion()).thenReturn("old@1");
        service = new ContentModerationService(cases, store, inference, new ModerationDecisionEngine(), settings, mock(ak.dev.nibras.app.moderation.service.ModerationApplierRegistry.class),
                mock(ModerationNotifier.class), mock(ModerationRecorder.class), keywords, mock(ModerationEventPublisher.class), new ModerationProperties(), new ObjectMapper(),
                v2.service());
    }

    private ModerationSubmission comment() {
        return ModerationSubmission.of(ModeratedEntityType.POST_COMMENT, UUID.randomUUID().toString(), author).parent(UUID.randomUUID().toString()).field("body", TEXT);
    }

    private ModerationCase savedCase() {
        ArgumentCaptor<ModerationCase> c = ArgumentCaptor.forClass(ModerationCase.class);
        verify(store, Mockito.atLeastOnce()).save(c.capture());
        return c.getValue();
    }

    @Test
    void offRunsTheOldPipelineExactlyAsBeforeAndKeepsItsText() {
        ModerationOutcome out = service.submit(comment());
        assertThat(out.approved()).isTrue();
        assertThat(out.decisionId()).isNull();
        verify(inference).scoreBatch(any(), any());
        assertThat(savedCase().getFields()).extracting(ModerationCaseField::getText).contains(TEXT);
        assertThat(v2.storedRows()).isZero();
    }

    @Test
    void shadowLeavesTheOldPipelineInChargeAndStoresOnlyANobodyDecision() {
        v2.mode("comment", "shadow", 0);
        v2.score(0.99);
        ModerationOutcome out = service.submit(comment());
        assertThat(out.approved()).as("the old scorer decides").isTrue();
        verify(inference).scoreBatch(any(), any());
        assertThat(v2.shadowRows()).isEqualTo(1);
        assertThat(out.decisionId()).isNull();
    }

    @Test
    void enforceReplacesTheOldScorerRefusesWithADecisionIdAndNeverStoresTheText() {
        v2.mode("comment", "enforce", 100);
        v2.score(0.99);
        ModerationOutcome out = service.submit(comment());
        assertThat(out.rejected()).isTrue();
        assertThat(out.reasonCode()).isEqualTo(ModerationOutcome.REASON_TEXT_V2);
        assertThat(out.decisionId()).isNotNull();
        assertThat(out.appealable()).isTrue();
        verify(inference, never()).scoreBatch(any(), any());
        ModerationCase c = savedCase();
        assertThat(c.getFields().stream().map(ModerationCaseField::getText).toList()).as("v2 never writes moderation_case_fields.text").doesNotContain(TEXT);
        assertThat(service.rejection(out)).isInstanceOfSatisfying(ContentRejectedException.class, e -> {
            assertThat(e.getMessageKey()).isEqualTo("mod.block");
            assertThat(e.getDecisionId()).isEqualTo(out.decisionId());
            assertThat(e.isAppealable()).isTrue();
            assertThat(e.getErrorCode()).isEqualTo("CONTENT_REJECTED");
        });
    }

    @Test
    void aModelOutageNeverReachesTheOldFailClosedPathAndTheTextIsPublished() {
        v2.mode("comment", "enforce", 100);
        v2.modelDown();
        when(inference.scoreBatch(any(), any())).thenThrow(new InferenceUnavailableException("down"));
        ModerationOutcome out = service.submit(comment());
        assertThat(out.approved()).isTrue();
        verify(inference, never()).scoreBatch(any(), any());
    }

    @Test
    void aListedWordHoldsTheItemForAPerson() {
        v2.mode("comment", "lexicon_only", 100);
        v2.liveWord("harassment", 3);
        ModerationOutcome out = service.submit(ModerationSubmission.of(ModeratedEntityType.POST_COMMENT, UUID.randomUUID().toString(), author).parent(UUID.randomUUID().toString())
                .field("body", TEXT + " " + v2LISTED()));
        assertThat(out.held()).isTrue();
        assertThat(out.decisionId()).isNotNull();
    }

    private static String v2LISTED() {
        return "alphaword";
    }

    @Test
    void chatIsNeverRejectedByScoreItIsLimitedAndTheAnswerCarriesTheFlag() {
        v2.mode("chat", "enforce", 100);
        v2.score(0.999);
        ModerationOutcome out = service.submit(ModerationSubmission.of(ModeratedEntityType.CHAT_MESSAGE, UUID.randomUUID().toString(), author).field("body", TEXT));
        assertThat(out.rejected()).isFalse();
        assertThat(out.approved()).isTrue();
        assertThat(out.limited()).isTrue();
    }

    @Test
    void theOldBlocklistStillComesFirst() {
        v2.mode("comment", "enforce", 100);
        when(keywords.blockOrFlag(any())).thenThrow(new ak.dev.nibras.app.common.exception.BadRequestException("blocked", "BLOCKED"));
        ModerationOutcome out = service.submit(comment());
        assertThat(out.rejected()).isTrue();
        assertThat(out.reasonCode()).isEqualTo(ModerationOutcome.REASON_BLOCKLIST);
        assertThat(v2.storedRows()).as("v2 had nothing to add").isZero();
    }

    @Test
    void theSevenArgumentOutcomeConstructorStillWorks() {
        ModerationOutcome o = new ModerationOutcome(ak.dev.nibras.app.moderation.enums.ModerationStatus.APPROVED, UUID.randomUUID(), null, 0, null, "x", null);
        assertThat(o.approved()).isTrue();
        assertThat(o.decisionId()).isNull();
        assertThat(o.limited()).isFalse();
    }
}
