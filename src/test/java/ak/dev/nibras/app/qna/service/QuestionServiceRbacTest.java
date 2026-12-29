package ak.dev.nibras.app.qna.service;

import ak.dev.nibras.app.common.exception.ForbiddenException;
import ak.dev.nibras.app.qna.dto.request.EditAnswerRequest;
import ak.dev.nibras.app.qna.dto.request.EditQuestionRequest;
import ak.dev.nibras.app.qna.entity.Question;
import ak.dev.nibras.app.qna.entity.QuestionAnswer;
import ak.dev.nibras.app.qna.enums.QuestionStatus;
import ak.dev.nibras.app.qna.repository.AnswerAttachmentRepository;
import ak.dev.nibras.app.qna.repository.QuestionAnswerRepository;
import ak.dev.nibras.app.qna.repository.QuestionRepository;
import ak.dev.nibras.app.qna.search.service.QnaSearchService;
import ak.dev.nibras.app.qna.service.impl.QuestionServiceImpl;
import ak.dev.nibras.app.user.entity.User;
import ak.dev.nibras.app.user.enums.Role;
import ak.dev.nibras.app.user.repository.UserRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/**
 * RBAC on the REAL Q&A service (collaborators mocked): who may edit / manage / take down a question or an answer.
 *
 * <ul>
 *   <li>the author edits and manages; nobody else does — an ADMIN and the asker (for answers) included;</li>
 *   <li>an ADMIN moderates through the explicit {@code moderate*} methods only; a non-admin cannot use them;</li>
 *   <li>any member — no scholar/researcher needed — can ask and answer (the publishing gates are gone).</li>
 * </ul>
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class QuestionServiceRbacTest {

    @Mock QuestionRepository questionRepository;
    @Mock QuestionAnswerRepository answerRepository;
    @Mock AnswerAttachmentRepository attachmentRepository;
    @Mock UserRepository userRepository;
    @Mock QnaSearchService qnaSearch;
    @Mock ak.dev.nibras.app.media.repository.MediaAssetRepository coverAssets;
    @Mock ak.dev.nibras.app.post.cassandra.service.PostMediaResolver coverResolver;
    @Mock ak.dev.nibras.app.common.cache.RateLimiter rateLimiter;
    @InjectMocks QuestionServiceImpl service;

    final UUID asker = UUID.randomUUID();
    final UUID answerer = UUID.randomUUID();
    final UUID adminId = UUID.randomUUID();
    final UUID plainUser = UUID.randomUUID();
    final UUID qid = UUID.randomUUID();
    final UUID aid = UUID.randomUUID();
    Question question;
    QuestionAnswer answer;

    static User user(UUID id, Role role) {
        return User.builder().id(id).role(role).build();
    }

    @BeforeEach
    void setUp() {
        User askerU = user(asker, Role.USER);
        User answererU = user(answerer, Role.USER);
        question = Question.builder().id(qid).author(askerU).status(QuestionStatus.OPEN).title("t").body("b").build();
        answer = QuestionAnswer.builder().id(aid).questionId(qid).author(answererU).body("answer").build();
        when(questionRepository.findByIdAndDeletedAtIsNull(qid)).thenReturn(Optional.of(question));
        when(questionRepository.save(any())).thenAnswer(i -> i.getArgument(0));
        when(answerRepository.findByIdAndQuestionIdAndDeletedAtIsNull(aid, qid)).thenReturn(Optional.of(answer));
        when(userRepository.findById(asker)).thenReturn(Optional.of(askerU));
        when(userRepository.findById(answerer)).thenReturn(Optional.of(answererU));
        when(userRepository.findById(plainUser)).thenReturn(Optional.of(user(plainUser, Role.USER)));
        when(userRepository.findById(adminId)).thenReturn(Optional.of(user(adminId, Role.ADMIN)));
    }

    // ── EDIT / question-level management: the author only ───────────────────

    @Test void adminCannotEditSomeoneElsesQuestion() {
        assertThrows(ForbiddenException.class, () -> service.editQuestion(qid, new EditQuestionRequest(), adminId, null));
        verify(questionRepository, never()).save(any());
    }

    @Test void anotherMemberCannotEditAQuestion() {
        assertThrows(ForbiddenException.class, () -> service.editQuestion(qid, new EditQuestionRequest(), plainUser, null));
    }

    @Test void adminCannotUseTheAuthorsManagementActions() {
        assertThrows(ForbiddenException.class, () -> service.closeQuestion(qid, adminId, "x"));
        assertThrows(ForbiddenException.class, () -> service.reopenQuestion(qid, adminId));
        assertThrows(ForbiddenException.class, () -> service.archiveQuestion(qid, adminId));
        assertThrows(ForbiddenException.class, () -> service.deleteQuestion(qid, adminId));
        assertThrows(ForbiddenException.class, () -> service.lockAnswers(qid, adminId));
        assertThrows(ForbiddenException.class, () -> service.unlockAnswers(qid, adminId));
        assertThrows(ForbiddenException.class, () -> service.setAnswerLimit(qid, 3, adminId));
        assertThat(question.getStatus()).isEqualTo(QuestionStatus.OPEN);
        verify(questionRepository, never()).save(any());
    }

    @Test void theAuthorStillManagesTheirOwnQuestion() {
        service.closeQuestion(qid, asker, "done");
        assertThat(question.getStatus()).isEqualTo(QuestionStatus.CLOSED);
        service.reopenQuestion(qid, asker);
        assertThat(question.getStatus()).isEqualTo(QuestionStatus.OPEN);
        service.archiveQuestion(qid, asker);
        assertThat(question.getStatus()).isEqualTo(QuestionStatus.ARCHIVED);
    }

    // ── EDIT of an answer: the answer's author only ─────────────────────────

    @Test void neitherAnAdminNorTheAskerCanEditSomeoneElsesAnswer() {
        EditAnswerRequest req = new EditAnswerRequest();
        req.setBody("rewritten by someone else");
        assertThrows(ForbiddenException.class, () -> service.editAnswer(qid, aid, req, adminId));
        assertThrows(ForbiddenException.class, () -> service.editAnswer(qid, aid, req, asker));
        assertThrows(ForbiddenException.class, () -> service.editAnswer(qid, aid, req, plainUser));
        assertThat(answer.getBody()).isEqualTo("answer");
    }

    @Test void adminCannotChangeAnAnswersAttachmentsOrSources() {
        assertThrows(ForbiddenException.class, () -> service.deleteAttachment(qid, aid, UUID.randomUUID(), adminId));
        assertThrows(ForbiddenException.class, () -> service.deleteSource(qid, aid, UUID.randomUUID(), adminId));
    }

    @Test void deletingAnAnswerAsADirectActionIsForTheAnswerAuthorOrTheThreadOwner_neverAnAdmin() {
        assertThrows(ForbiddenException.class, () -> service.deleteAnswer(qid, aid, adminId));
        assertThrows(ForbiddenException.class, () -> service.deleteAnswer(qid, aid, plainUser));
    }

    // ── MODERATION: ADMIN only, through the explicit methods ────────────────

    @Test void adminModeratesThroughTheExplicitMethods() {
        service.moderateCloseQuestion(qid, adminId, "policy violation");
        assertThat(question.getStatus()).isEqualTo(QuestionStatus.CLOSED);
        service.moderateReopenQuestion(qid, adminId);
        assertThat(question.getStatus()).isEqualTo(QuestionStatus.OPEN);
        service.moderateArchiveQuestion(qid, adminId);
        assertThat(question.getStatus()).isEqualTo(QuestionStatus.ARCHIVED);
    }

    @Test void aNonAdminCannotUseTheModerationMethods() {
        for (UUID actor : new UUID[]{plainUser, asker, answerer}) {
            ForbiddenException e = assertThrows(ForbiddenException.class, () -> service.moderateCloseQuestion(qid, actor, "reason"));
            assertThat(e.getErrorCode()).isEqualTo("MODERATION_ADMIN_ONLY");
            assertThrows(ForbiddenException.class, () -> service.moderateReopenQuestion(qid, actor));
            assertThrows(ForbiddenException.class, () -> service.moderateArchiveQuestion(qid, actor));
            assertThrows(ForbiddenException.class, () -> service.moderateDeleteQuestion(qid, actor));
            assertThrows(ForbiddenException.class, () -> service.moderateDeleteAnswer(qid, aid, actor));
        }
        assertThat(question.getStatus()).isEqualTo(QuestionStatus.OPEN);
    }

    // ── CREATE: any member ──────────────────────────────────────────────────

    @Test void thereIsNoScholarOrResearcherGateOnAsking() throws Exception {
        // The publishing gate used to throw Forbidden for a plain USER before doing anything else. With it gone the call
        // gets past authorization; the (mock-less) deeper logic may fail for other reasons, but never with a role refusal.
        var req = new ak.dev.nibras.app.qna.dto.request.CreateQuestionRequest();
        try {
            service.createQuestion(req, plainUser);
        } catch (ForbiddenException forbidden) {
            throw new AssertionError("a plain USER must be allowed to ask a question, but got: " + forbidden.getMessage());
        } catch (Exception other) {
            // anything else is irrelevant here: authorization passed
        }
    }

    // ── Q&A v2: cover image, replies, accepted answers ──────────────────────

    @Test void adminCannotSetOrRemoveSomeoneElsesCover() {
        EditQuestionRequest set = new EditQuestionRequest();
        set.setCoverMediaId(UUID.randomUUID());
        EditQuestionRequest remove = new EditQuestionRequest();
        remove.setRemoveCover(true);
        question.setCoverMediaId(UUID.randomUUID());
        UUID before = question.getCoverMediaId();
        for (UUID actor : new UUID[]{adminId, plainUser, answerer}) {
            assertThrows(ForbiddenException.class, () -> service.editQuestion(qid, set, actor, null));
            assertThrows(ForbiddenException.class, () -> service.editQuestion(qid, remove, actor, null));
        }
        assertThat(question.getCoverMediaId()).isEqualTo(before);
        verify(questionRepository, never()).save(any());
    }

    @Test void theAuthorCanRemoveTheirCover() {
        question.setCoverMediaId(UUID.randomUUID());
        EditQuestionRequest remove = new EditQuestionRequest();
        remove.setRemoveCover(true);
        try { service.editQuestion(qid, remove, asker, null); } catch (RuntimeException ignored) { /* deeper mocks are absent */ }
        assertThat(question.getCoverMediaId()).isNull();
    }

    private static ak.dev.nibras.app.media.entity.MediaAsset asset(UUID owner, ak.dev.nibras.app.media.enums.MediaAssetType type,
                                                                    ak.dev.nibras.app.media.enums.MediaStatus status, Long bytes) {
        var a = new ak.dev.nibras.app.media.entity.MediaAsset();
        a.setOwnerId(owner);
        a.setType(type);
        a.setStatus(status);
        a.setOriginalBytes(bytes);
        return a;
    }

    private String coverError(UUID mediaId, UUID owner) {
        try {
            var m = QuestionServiceImpl.class.getDeclaredMethod("validateCover", UUID.class, UUID.class);
            m.setAccessible(true);
            m.invoke(service, mediaId, owner);
            return null;
        } catch (java.lang.reflect.InvocationTargetException e) {
            return ((ak.dev.nibras.app.common.exception.AppException) e.getCause()).getErrorCode();
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    @Test void aCoverMustBeAnImageTheAuthorOwnsThatIsUsableAndUnderTenMegabytes() {
        UUID id = UUID.randomUUID();
        var ok = asset(asker, ak.dev.nibras.app.media.enums.MediaAssetType.IMAGE, ak.dev.nibras.app.media.enums.MediaStatus.READY, 2_000_000L);
        when(coverAssets.findById(id)).thenReturn(Optional.of(ok));
        assertThat(coverError(id, asker)).isNull();
        assertThat(coverError(id, plainUser)).isEqualTo("MEDIA_NOT_FOUND");   // someone else's asset
        assertThat(coverError(id, adminId)).isEqualTo("MEDIA_NOT_FOUND");     // an ADMIN cannot attach a member's asset either

        when(coverAssets.findById(id)).thenReturn(Optional.of(
                asset(asker, ak.dev.nibras.app.media.enums.MediaAssetType.VIDEO, ak.dev.nibras.app.media.enums.MediaStatus.READY, 1L)));
        assertThat(coverError(id, asker)).isEqualTo("COVER_NOT_IMAGE");

        when(coverAssets.findById(id)).thenReturn(Optional.of(
                asset(asker, ak.dev.nibras.app.media.enums.MediaAssetType.IMAGE, ak.dev.nibras.app.media.enums.MediaStatus.PENDING, 1L)));
        assertThat(coverError(id, asker)).isEqualTo("MEDIA_NOT_READY");

        when(coverAssets.findById(id)).thenReturn(Optional.of(
                asset(asker, ak.dev.nibras.app.media.enums.MediaAssetType.IMAGE, ak.dev.nibras.app.media.enums.MediaStatus.READY, 11L * 1024 * 1024)));
        assertThat(coverError(id, asker)).isEqualTo("COVER_TOO_LARGE");
    }

    @Test void aReplyCannotBeReactedTo() {
        QuestionAnswer reply = QuestionAnswer.builder().id(UUID.randomUUID()).questionId(qid).parentAnswerId(aid)
                .author(user(answerer, Role.USER)).body("reply").build();
        when(answerRepository.findByIdAndQuestionIdAndDeletedAtIsNull(reply.getId(), qid)).thenReturn(Optional.of(reply));
        var react = new ak.dev.nibras.app.qna.dto.request.ReactToAnswerRequest();
        var e = assertThrows(ak.dev.nibras.app.common.exception.ConflictException.class,
                () -> service.reactToAnswer(qid, reply.getId(), react, plainUser));
        assertThat(e.getErrorCode()).isEqualTo("QNA_REPLY_REACTIONS_DISABLED");
        assertThrows(ak.dev.nibras.app.common.exception.ConflictException.class,
                () -> service.removeAnswerReaction(qid, reply.getId(), plainUser));
    }

    @Test void acceptedAnswersNoLongerExistInTheContract() {
        assertThat(java.util.Arrays.stream(QuestionService.class.getMethods()).map(java.lang.reflect.Method::getName))
                .doesNotContain("acceptAnswer", "unacceptAnswer");
        assertThat(java.util.Arrays.stream(ak.dev.nibras.app.qna.dto.response.QuestionResponse.class.getRecordComponents())
                .map(java.lang.reflect.RecordComponent::getName))
                .doesNotContain("hasAcceptedAnswer", "acceptedAnswerCount").contains("cover");
        assertThat(java.util.Arrays.stream(ak.dev.nibras.app.qna.dto.response.QuestionAnswerResponse.class.getRecordComponents())
                .map(java.lang.reflect.RecordComponent::getName)).doesNotContain("accepted");
        assertThat(java.util.Arrays.stream(ak.dev.nibras.app.qna.realtime.QnaRealtimeEventType.values()).map(Enum::name))
                .doesNotContain("ANSWER_ACCEPTED", "ANSWER_UNACCEPTED");
    }
}
