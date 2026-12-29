package ak.dev.nibras.app.moderation.workflow;

import ak.dev.nibras.app.common.tag.service.ContentTagService;
import ak.dev.nibras.app.moderation.applier.ResearchModerationApplier;
import ak.dev.nibras.app.moderation.entity.ModerationCase;
import ak.dev.nibras.app.moderation.enums.ModeratedEntityType;
import ak.dev.nibras.app.moderation.enums.ModerationStatus;
import ak.dev.nibras.app.qna.entity.QuestionAnswer;
import ak.dev.nibras.app.qna.repository.QuestionAnswerRepository;
import ak.dev.nibras.app.qna.search.service.AnswerSearchService;
import ak.dev.nibras.app.qna.service.impl.QuestionServiceImpl;
import ak.dev.nibras.app.research.entity.Research;
import ak.dev.nibras.app.research.enums.ResearchStatus;
import ak.dev.nibras.app.research.repository.ResearchRepository;
import ak.dev.nibras.app.research.search.service.ResearchSearchService;
import ak.dev.nibras.app.research.service.impl.ResearchServiceImpl;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.test.util.ReflectionTestUtils;

import java.lang.reflect.Method;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * BF3: a file attached to an ALREADY published paper or answer holds the whole item in ENFORCE (not only the file), and
 * its release is an edit — no second first-publication fan-out. Decisions are tested with the collaborators mocked; the
 * waits SQL itself is covered by ContentMediaGateIT.
 */
class PublishedContentMediaHoldTest {

    final UUID paperId = UUID.randomUUID(), asset = UUID.randomUUID();
    final LocalDateTime published = LocalDateTime.of(2026, 3, 1, 10, 0);

    ContentMediaGate gate;

    @BeforeEach
    void setUp() {
        gate = mock(ContentMediaGate.class);
        when(gate.enforcing()).thenReturn(true);
        when(gate.unapproved(anyCollection())).thenReturn(List.of(asset));
    }

    private Research paper(ResearchStatus status, LocalDateTime publishedAt, ModerationStatus mod) {
        Research r = new Research();
        r.setId(paperId);
        r.setStatus(status);
        r.setPublishedAt(publishedAt);
        r.setModerationStatus(mod);
        return r;
    }

    // ── research: hold ─────────────────────────────────────────────────────────

    private ResearchServiceImpl researchService(ResearchRepository repo, ResearchSearchService search, ContentTagService tags) {
        ResearchServiceImpl svc = mock(ResearchServiceImpl.class, CALLS_REAL_METHODS);
        ReflectionTestUtils.setField(svc, "contentMediaGate", gate);
        ReflectionTestUtils.setField(svc, "researchRepo", repo);
        ReflectionTestUtils.setField(svc, "researchSearch", search);
        ReflectionTestUtils.setField(svc, "contentTagService", tags);
        return svc;
    }

    private static boolean hold(ResearchServiceImpl svc, Research r, Object... refs) throws Exception {
        Method m = ResearchServiceImpl.class.getDeclaredMethod("holdPublishedForNewMedia", Research.class, Object[].class);
        m.setAccessible(true);
        return (boolean) m.invoke(svc, r, refs);
    }

    @Test @DisplayName("published paper + unapproved new file (ENFORCE): the whole paper goes back to DRAFT/PENDING, de-indexed, untagged, waits registered")
    void researchHeld() throws Exception {
        ResearchRepository repo = mock(ResearchRepository.class);
        ResearchSearchService search = mock(ResearchSearchService.class);
        ContentTagService tags = mock(ContentTagService.class);
        ResearchServiceImpl svc = researchService(repo, search, tags);
        Research r = paper(ResearchStatus.PUBLISHED, published, ModerationStatus.APPROVED);

        assertThat(hold(svc, r, asset, "media/" + asset + "/cover.webp")).isTrue();
        assertThat(r.getStatus()).isEqualTo(ResearchStatus.DRAFT);
        assertThat(r.getModerationStatus()).isEqualTo(ModerationStatus.PENDING);
        assertThat(r.getPublishedAt()).isEqualTo(published);            // the citation date never moves
        verify(repo).save(r);
        verify(search).indexAsync(r);                                    // a DRAFT is deleted from the catalog
        verify(tags).untag(paperId);
        verify(gate).registerWaits(ModeratedEntityType.RESEARCH, paperId, List.of(asset));
    }

    @Test @DisplayName("no hold: a draft (first publish handles it), a paper whose new files are approved, or a non-enforcing mode")
    void researchNotHeld() throws Exception {
        ResearchRepository repo = mock(ResearchRepository.class);
        ResearchServiceImpl svc = researchService(repo, mock(ResearchSearchService.class), mock(ContentTagService.class));

        assertThat(hold(svc, paper(ResearchStatus.DRAFT, null, null), asset)).isFalse();
        when(gate.unapproved(anyCollection())).thenReturn(List.of());
        assertThat(hold(svc, paper(ResearchStatus.PUBLISHED, published, ModerationStatus.APPROVED), asset)).isFalse();
        when(gate.unapproved(anyCollection())).thenReturn(List.of(asset));
        when(gate.enforcing()).thenReturn(false);
        assertThat(hold(svc, paper(ResearchStatus.PUBLISHED, published, ModerationStatus.APPROVED), asset)).isFalse();
        verifyNoInteractions(repo);
        verify(gate, never()).registerWaits(any(), any(), any());
    }

    // ── research: release ──────────────────────────────────────────────────────

    @SuppressWarnings("unchecked")
    private ResearchModerationApplier applier(ResearchRepository repo, ResearchServiceImpl svc) {
        ObjectProvider<ResearchServiceImpl> provider = mock(ObjectProvider.class);
        when(provider.getObject()).thenReturn(svc);
        return new ResearchModerationApplier(repo, mock(ResearchSearchService.class), mock(ContentTagService.class), provider);
    }

    private static ModerationCase stub(String reason) {
        return ModerationCase.builder().entityType(ModeratedEntityType.RESEARCH).entityRef("x").reasonCode(reason).build();
    }

    @Test @DisplayName("release after a MEDIA edit-hold: published again as an EDIT — no mention / publish fan-out, date kept")
    void researchMediaEditRelease() {
        ResearchRepository repo = mock(ResearchRepository.class);
        ResearchServiceImpl svc = mock(ResearchServiceImpl.class);
        Research r = paper(ResearchStatus.DRAFT, published, ModerationStatus.PENDING);
        when(repo.findByIdAndDeletedAtIsNull(any())).thenReturn(Optional.of(r));
        ModerationCase c = ModerationCase.builder().entityType(ModeratedEntityType.RESEARCH).entityRef(paperId.toString())
                .reasonCode(ContentMediaGate.MEDIA_DECISION).build();

        applier(repo, svc).onApproved(c);

        assertThat(r.getStatus()).isEqualTo(ResearchStatus.PUBLISHED);
        assertThat(r.getModerationStatus()).isEqualTo(ModerationStatus.APPROVED);
        assertThat(r.getPublishedAt()).isEqualTo(published);
        verify(svc).republishAfterEditHold(eq(r), any());
        verify(svc, never()).publishFanout(any(), any());
        verify(svc).evictResearchCaches(paperId);
    }

    @Test @DisplayName("a FIRST publication held for media, and a TEXT verdict on an edit, keep the full publish path")
    void researchOtherReleasesUnchanged() {
        ResearchRepository repo = mock(ResearchRepository.class);
        ResearchServiceImpl svc = mock(ResearchServiceImpl.class);

        Research first = paper(ResearchStatus.DRAFT, null, ModerationStatus.PENDING);
        when(repo.findByIdAndDeletedAtIsNull(any())).thenReturn(Optional.of(first));
        applier(repo, svc).onApproved(ModerationCase.builder().entityType(ModeratedEntityType.RESEARCH)
                .entityRef(paperId.toString()).reasonCode(ContentMediaGate.MEDIA_DECISION).build());
        verify(svc).publishFanout(eq(first), any());
        assertThat(first.getPublishedAt()).isNotNull();

        reset(svc);
        Research textEdit = paper(ResearchStatus.DRAFT, published, ModerationStatus.IN_REVIEW);
        when(repo.findByIdAndDeletedAtIsNull(any())).thenReturn(Optional.of(textEdit));
        applier(repo, svc).onApproved(ModerationCase.builder().entityType(ModeratedEntityType.RESEARCH)
                .entityRef(paperId.toString()).reasonCode("MODEL").build());
        verify(svc).publishFanout(eq(textEdit), any());
        verify(svc, never()).republishAfterEditHold(any(), any());
    }

    // ── Q&A answers ────────────────────────────────────────────────────────────

    private static boolean holdAnswer(QuestionServiceImpl svc, QuestionAnswer a, Object... refs) throws Exception {
        Method m = QuestionServiceImpl.class.getDeclaredMethod("holdPublishedAnswerForNewMedia", QuestionAnswer.class, Object[].class);
        m.setAccessible(true);
        return (boolean) m.invoke(svc, a, refs);
    }

    @Test @DisplayName("published answer + unapproved new attachment (ENFORCE): the answer is held (PENDING), de-indexed, waits registered")
    void answerHeld() throws Exception {
        QuestionAnswerRepository repo = mock(QuestionAnswerRepository.class);
        AnswerSearchService search = mock(AnswerSearchService.class);
        QuestionServiceImpl svc = mock(QuestionServiceImpl.class, CALLS_REAL_METHODS);
        ReflectionTestUtils.setField(svc, "contentMediaGate", gate);
        ReflectionTestUtils.setField(svc, "answerRepository", repo);
        ReflectionTestUtils.setField(svc, "answerSearch", search);

        QuestionAnswer a = new QuestionAnswer();
        UUID answerId = UUID.randomUUID();
        a.setId(answerId);
        a.setPublishedAt(published);
        a.setModerationStatus(ModerationStatus.APPROVED);
        assertThat(holdAnswer(svc, a, asset)).isTrue();
        assertThat(a.getModerationStatus()).isEqualTo(ModerationStatus.PENDING);
        assertThat(a.getPublishedAt()).isEqualTo(published);              // release = edit (publishAnswer sees a stamp)
        verify(repo).save(a);
        verify(search).indexAsync(a);
        verify(gate).registerWaits(ModeratedEntityType.QNA_ANSWER, answerId, List.of(asset));

        // never-published, already-held, or nothing unapproved: no hold
        reset(repo, search);
        QuestionAnswer fresh = new QuestionAnswer();
        fresh.setId(UUID.randomUUID());
        assertThat(holdAnswer(svc, fresh, asset)).isFalse();
        QuestionAnswer held = new QuestionAnswer();
        held.setId(UUID.randomUUID());
        held.setPublishedAt(published);
        held.setModerationStatus(ModerationStatus.IN_REVIEW);
        assertThat(holdAnswer(svc, held, asset)).isFalse();
        when(gate.unapproved(anyCollection())).thenReturn(List.of());
        assertThat(holdAnswer(svc, a, asset)).isFalse();
        verifyNoInteractions(repo, search);
    }
}
