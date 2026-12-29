package ak.dev.nibras.app.qna.service;

import ak.dev.nibras.app.common.cache.CounterCache;
import ak.dev.nibras.app.common.cache.DedupGuard;
import ak.dev.nibras.app.common.cache.RateLimiter;
import ak.dev.nibras.app.common.exception.AppException;
import ak.dev.nibras.app.common.exception.BadRequestException;
import ak.dev.nibras.app.moderation.service.ContentModerationService;
import ak.dev.nibras.app.moderation.service.ModerationOutcome;
import ak.dev.nibras.app.moderation.workflow.ContentMediaGate;
import ak.dev.nibras.app.qna.dto.request.CreateAnswerRequest;
import ak.dev.nibras.app.qna.entity.Question;
import ak.dev.nibras.app.qna.entity.QuestionAnswer;
import ak.dev.nibras.app.qna.enums.QuestionStatus;
import ak.dev.nibras.app.qna.repository.QuestionAnswerRepository;
import ak.dev.nibras.app.qna.repository.QuestionRepository;
import ak.dev.nibras.app.qna.search.service.AnswerSearchService;
import ak.dev.nibras.app.qna.search.service.QnaSearchService;
import ak.dev.nibras.app.qna.service.impl.QuestionServiceImpl;
import ak.dev.nibras.app.user.entity.User;
import ak.dev.nibras.app.user.enums.Role;
import ak.dev.nibras.app.user.repository.UserRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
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
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/**
 * Who may post a new answer / reply, after Q&amp;A v2 (docs/qna/QNA_V2.md): there are no accepted answers, so
 * {@code ANSWERED} only means "has at least one answer" and must behave exactly like {@code OPEN} for new answers. The
 * server guard in {@code addAnswer} is table-driven here against the SAME inputs as {@code QuestionMapper.acceptsNewAnswers}
 * ({@code QuestionMapperAcceptsAnswersTest}), so the flag the clients trust and the rule the server enforces cannot drift.
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class QuestionAnsweringConsistencyTest {

    @Mock QuestionRepository questionRepository;
    @Mock QuestionAnswerRepository answerRepository;
    @Mock UserRepository userRepository;
    @Mock RateLimiter rateLimiter;
    @Mock DedupGuard dedupGuard;
    @Mock ak.dev.nibras.app.common.service.SocialGuard socialGuard;
    @Mock ContentModerationService contentModeration;
    @Mock ContentMediaGate contentMediaGate;
    @Mock AnswerSearchService answerSearch;
    @Mock QnaSearchService qnaSearch;
    @Mock CounterCache counterCache;
    @Mock ak.dev.nibras.app.rabbitmq.publisher.QuestionEventPublisher eventPublisher;
    @Mock ak.dev.nibras.app.qna.repository.AnswerReactionRepository reactionRepository;
    @Mock ak.dev.nibras.app.common.service.MentionService mentionService;
    @Mock ak.dev.nibras.app.feed.social.FeedSignals feedSignals;
    @Mock ak.dev.nibras.app.qna.realtime.QnaRealtimeBroadcaster realtime;
    @Mock ak.dev.nibras.app.activity.service.UserActivityService userActivityService;
    @Mock ak.dev.nibras.app.qna.mapper.QuestionMapper mapper;
    @InjectMocks QuestionServiceImpl service;

    final UUID asker = UUID.randomUUID();
    final UUID member = UUID.randomUUID();
    final UUID qid = UUID.randomUUID();
    final UUID parentId = UUID.randomUUID();
    Question question;

    static User user(UUID id) { return User.builder().id(id).role(Role.USER).username("u" + id.toString().substring(0, 4)).build(); }

    @BeforeEach
    void setUp() {
        question = Question.builder().id(qid).author(user(asker)).status(QuestionStatus.OPEN).title("t").body("b").build();
        when(questionRepository.findByIdAndDeletedAtIsNull(qid)).thenReturn(Optional.of(question));
        when(userRepository.findById(asker)).thenReturn(Optional.of(user(asker)));
        when(userRepository.findById(member)).thenReturn(Optional.of(user(member)));
        when(dedupGuard.isDuplicate(any(), any(), any(), any())).thenReturn(false);
        when(contentModeration.submitOrThrow(any())).thenReturn(ModerationOutcome.passthrough(ModerationOutcome.REASON_DISABLED));
        when(answerRepository.save(any())).thenAnswer(i -> {
            QuestionAnswer a = i.getArgument(0);
            if (a.getId() == null) a.setId(UUID.randomUUID());
            return a;
        });
        QuestionAnswer parent = QuestionAnswer.builder().id(parentId).questionId(qid).author(user(member)).body("parent").build();
        when(answerRepository.findByIdAndQuestionIdAndDeletedAtIsNull(parentId, qid)).thenReturn(Optional.of(parent));
        when(answerRepository.findById(parentId)).thenReturn(Optional.of(parent));
    }

    private static CreateAnswerRequest request(UUID parent) {
        CreateAnswerRequest r = new CreateAnswerRequest();
        r.setBody("a considered answer");
        r.setParentAnswerId(parent);
        return r;
    }

    private void set(QuestionStatus status, boolean locked, Integer max, long answers) {
        question.setStatus(status);
        question.setAnswersLocked(locked);
        question.setMaxAnswers(max);
        question.setAnswerCount(answers);
    }

    /** The error code the answer-create guard raises for this state, or "ACCEPTED" when the answer goes through. */
    private String outcome(boolean reply, UUID actor) {
        try {
            service.addAnswer(qid, request(reply ? parentId : null), actor);
            return "ACCEPTED";
        } catch (BadRequestException e) {
            return e.getErrorCode();
        }
    }

    // ── the guard: status × lock × cap × top-level / reply ──────────────────

    @ParameterizedTest(name = "{0}, locked={1}, max={2}, answers={3}, reply={4} -> {5}")
    @DisplayName("addAnswer: ANSWERED behaves like OPEN; CLOSED/ARCHIVED/locked/cap refuse")
    @CsvSource({
            // status,  locked, max, answers, reply, expected
            "OPEN,      false,  ,    0,       false, ACCEPTED",
            "ANSWERED,  false,  ,    3,       false, ACCEPTED",
            "OPEN,      false,  5,   2,       false, ACCEPTED",
            "ANSWERED,  false,  5,   2,       false, ACCEPTED",
            "ANSWERED,  false,  5,   4,       false, ACCEPTED",      // one slot left
            "OPEN,      false,  2,   2,       false, ANSWER_LIMIT_REACHED",
            "ANSWERED,  false,  2,   2,       false, ANSWER_LIMIT_REACHED",
            "ANSWERED,  false,  2,   9,       false, ANSWER_LIMIT_REACHED",
            "ANSWERED,  true,   ,    3,       false, ANSWERS_LOCKED",
            "OPEN,      true,   ,    0,       false, ANSWERS_LOCKED",
            "CLOSED,    false,  ,    3,       false, QUESTION_CLOSED",
            "ARCHIVED,  false,  ,    3,       false, QUESTION_CLOSED",
            "CLOSED,    true,   ,    3,       false, QUESTION_CLOSED",  // closed wins over locked
            "ARCHIVED,  true,   2,   2,       false, QUESTION_CLOSED",
            // replies: same status / lock rule, but the per-question cap counts top-level answers only
            "OPEN,      false,  ,    0,       true,  ACCEPTED",
            "ANSWERED,  false,  ,    3,       true,  ACCEPTED",
            "ANSWERED,  false,  2,   2,       true,  ACCEPTED",
            "ANSWERED,  true,   ,    3,       true,  ANSWERS_LOCKED",
            "CLOSED,    false,  ,    3,       true,  QUESTION_CLOSED",
            "ARCHIVED,  false,  ,    3,       true,  QUESTION_CLOSED",
    })
    void guardMatrix(QuestionStatus status, boolean locked, Integer max, long answers, boolean reply, String expected) {
        set(status, locked, max, answers);
        assertThat(outcome(reply, member)).isEqualTo(expected);
    }

    // ── the flag the clients trust agrees with the guard, for every combination ──

    @Test
    @DisplayName("the server guard and QuestionMapper.acceptsNewAnswers agree on every status × lock × cap combination")
    void flagAndGuardNeverDisagree() {
        var counters = mock(CounterCache.class);
        when(counters.getOr(any(), any(), anyString(), any())).thenAnswer(i -> ((java.util.function.LongSupplier) i.getArgument(3)).getAsLong());
        var mapper = new ak.dev.nibras.app.qna.mapper.QuestionMapper(counters, mock(ak.dev.nibras.app.media.service.MediaVariantHydrator.class));
        for (QuestionStatus status : QuestionStatus.values())
            for (boolean locked : new boolean[]{false, true})
                for (Integer max : new Integer[]{null, 1, 3})
                    for (long answers : new long[]{0, 1, 2, 3, 4}) {
                        set(status, locked, max, answers);
                        boolean flag = mapper.toQuestionResponse(question, false, null, java.util.List.of()).acceptsNewAnswers();
                        boolean guard = "ACCEPTED".equals(outcome(false, member));
                        assertThat(flag).as("flag vs guard for %s locked=%s max=%s answers=%s", status, locked, max, answers).isEqualTo(guard);
                    }
    }

    // ── there is no "own question" or "one answer per user" rule ────────────

    @Test
    @DisplayName("the asker may answer their own question, and one member may post several answers (no such server rule)")
    void noSelfAnswerOrOnePerUserRule() {
        set(QuestionStatus.ANSWERED, false, null, 1);
        assertThat(outcome(false, asker)).isEqualTo("ACCEPTED");
        assertThat(outcome(false, member)).isEqualTo("ACCEPTED");
        assertThat(outcome(false, member)).isEqualTo("ACCEPTED");
    }

    // ── the OPEN ⇄ ANSWERED lifecycle ───────────────────────────────────────

    @Test
    @DisplayName("publishing the first answer flips OPEN → ANSWERED through the conditional update only (never reopens CLOSED)")
    void publishingUsesTheConditionalFlip() {
        set(QuestionStatus.OPEN, false, null, 0);
        assertThat(outcome(false, member)).isEqualTo("ACCEPTED");
        verify(questionRepository).adjustAnswerCount(qid, 1);
        verify(questionRepository).markAnsweredIfOpen(qid);          // SQL: only WHERE status = 'OPEN'
        verify(questionRepository, never()).revertToOpenIfNoAnswers(any());
    }

    @Test
    @DisplayName("a reply never moves the question's answer count or status")
    void aReplyDoesNotTouchTheQuestionCounters() {
        set(QuestionStatus.ANSWERED, false, null, 2);
        assertThat(outcome(true, member)).isEqualTo("ACCEPTED");
        verify(questionRepository, never()).adjustAnswerCount(any(), anyLong());
        verify(questionRepository, never()).markAnsweredIfOpen(any());
    }

    @ParameterizedTest(name = "{0}, answers left={1} -> {2}")
    @DisplayName("reopen restores ANSWERED when answers exist, OPEN when none")
    @CsvSource({"CLOSED, 0, OPEN", "CLOSED, 4, ANSWERED", "ARCHIVED, 0, OPEN", "ARCHIVED, 1, ANSWERED"})
    void reopenRestoresTheRightStatus(QuestionStatus from, long answers, QuestionStatus expected) {
        set(from, false, null, answers);
        when(questionRepository.save(any())).thenAnswer(i -> i.getArgument(0));
        service.reopenQuestion(qid, asker);
        assertThat(question.getStatus()).isEqualTo(expected);
        // and the reopened question takes answers again, exactly like the flag says
        assertThat(outcome(false, member)).isEqualTo("ACCEPTED");
    }

    @Test
    @DisplayName("a locked thread stays locked through close → reopen (reopen never unlocks)")
    void reopenDoesNotUnlock() {
        set(QuestionStatus.CLOSED, true, null, 2);
        when(questionRepository.save(any())).thenAnswer(i -> i.getArgument(0));
        service.reopenQuestion(qid, asker);
        assertThat(question.getStatus()).isEqualTo(QuestionStatus.ANSWERED);
        assertThat(outcome(false, member)).isEqualTo("ANSWERS_LOCKED");
    }

    @Test
    @DisplayName("deleting the last answer of an ANSWERED question reverts it to OPEN; a CLOSED one stays CLOSED")
    void deletingTheLastAnswerRevertsOnlyAnswered() {
        for (var c : new Object[][]{{QuestionStatus.ANSWERED, QuestionStatus.OPEN}, {QuestionStatus.CLOSED, QuestionStatus.CLOSED}, {QuestionStatus.ARCHIVED, QuestionStatus.ARCHIVED}}) {
            set((QuestionStatus) c[0], false, null, 0);       // the count AFTER the delete
            UUID aid = UUID.randomUUID();
            QuestionAnswer a = QuestionAnswer.builder().id(aid).questionId(qid).author(user(member)).body("x").build();
            when(answerRepository.findByIdAndQuestionIdAndDeletedAtIsNull(aid, qid)).thenReturn(Optional.of(a));
            when(questionRepository.findById(qid)).thenReturn(Optional.of(question));
            service.deleteAnswer(qid, aid, member);
            assertThat(question.getStatus()).as("after the last answer is deleted from a %s question", c[0]).isEqualTo(c[1]);
        }
    }

    private static String anyString() { return org.mockito.ArgumentMatchers.anyString(); }
}
