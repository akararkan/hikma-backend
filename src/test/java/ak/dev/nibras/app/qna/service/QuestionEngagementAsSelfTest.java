package ak.dev.nibras.app.qna.service;

import ak.dev.nibras.app.activity.service.UserActivityService;
import ak.dev.nibras.app.common.cache.CounterCache;
import ak.dev.nibras.app.common.cache.RateLimiter;
import ak.dev.nibras.app.common.service.SocialGuard;
import ak.dev.nibras.app.qna.dto.request.ReactToAnswerRequest;
import ak.dev.nibras.app.qna.entity.AnswerReaction;
import ak.dev.nibras.app.qna.entity.Question;
import ak.dev.nibras.app.qna.entity.QuestionAnswer;
import ak.dev.nibras.app.qna.entity.QuestionSave;
import ak.dev.nibras.app.qna.entity.QuestionSaveId;
import ak.dev.nibras.app.qna.enums.QuestionStatus;
import ak.dev.nibras.app.qna.mapper.QuestionMapper;
import ak.dev.nibras.app.qna.realtime.QnaRealtimeBroadcaster;
import ak.dev.nibras.app.qna.repository.AnswerReactionRepository;
import ak.dev.nibras.app.qna.repository.QuestionAnswerRepository;
import ak.dev.nibras.app.qna.repository.QuestionRepository;
import ak.dev.nibras.app.qna.repository.QuestionSaveRepository;
import ak.dev.nibras.app.qna.service.impl.QuestionServiceImpl;
import ak.dev.nibras.app.rabbitmq.publisher.QuestionEventPublisher;
import ak.dev.nibras.app.user.entity.User;
import ak.dev.nibras.app.user.enums.Role;
import ak.dev.nibras.app.user.repository.UserRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/**
 * docs/security/RBAC.md §9: an ADMIN is an ordinary member for engagement. Whatever the actor's role, react / save /
 * unsave write ONE row keyed by the ACTOR's own id and move a counter only through the atomic ±1 queries — there is no
 * path that writes a number, and no path where "admin" changes whose row it is. Table-driven over every role.
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class QuestionEngagementAsSelfTest {

    enum Actor { ADMIN, MEMBER, ASKER }

    @Mock QuestionRepository questionRepository;
    @Mock QuestionAnswerRepository answerRepository;
    @Mock QuestionSaveRepository saveRepository;
    @Mock AnswerReactionRepository reactionRepository;
    @Mock UserRepository userRepository;
    @Mock RateLimiter rateLimiter;
    @Mock SocialGuard socialGuard;
    @Mock CounterCache counterCache;
    @Mock QnaRealtimeBroadcaster realtime;
    @Mock QuestionMapper mapper;
    @Mock QuestionEventPublisher eventPublisher;
    @Mock UserActivityService userActivityService;
    @InjectMocks QuestionServiceImpl service;

    final UUID asker = UUID.randomUUID();
    final UUID answerAuthor = UUID.randomUUID();
    final UUID admin = UUID.randomUUID();
    final UUID member = UUID.randomUUID();
    final UUID qid = UUID.randomUUID();
    final UUID aid = UUID.randomUUID();
    Question question;
    QuestionAnswer answer;

    static User user(UUID id, Role role) { return User.builder().id(id).role(role).username("u" + id.toString().substring(0, 5)).build(); }

    UUID actorId(Actor a) { return switch (a) { case ADMIN -> admin; case MEMBER -> member; case ASKER -> asker; }; }

    @BeforeEach
    void setUp() {
        question = Question.builder().id(qid).author(user(asker, Role.USER)).status(QuestionStatus.ANSWERED).title("t").body("b").build();
        answer = QuestionAnswer.builder().id(aid).questionId(qid).author(user(answerAuthor, Role.USER)).body("a").build();
        when(questionRepository.findByIdAndDeletedAtIsNull(qid)).thenReturn(Optional.of(question));
        when(questionRepository.findById(qid)).thenReturn(Optional.of(question));
        when(answerRepository.findByIdAndQuestionIdAndDeletedAtIsNull(aid, qid)).thenReturn(Optional.of(answer));
        when(answerRepository.findById(aid)).thenReturn(Optional.of(answer));
        when(userRepository.findById(admin)).thenReturn(Optional.of(user(admin, Role.ADMIN)));
        when(userRepository.findById(member)).thenReturn(Optional.of(user(member, Role.USER)));
        when(userRepository.findById(asker)).thenReturn(Optional.of(user(asker, Role.USER)));
        when(saveRepository.existsById(any())).thenReturn(false);
        when(reactionRepository.findByAnswerIdAndUserId(any(), any())).thenReturn(Optional.empty());
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Actor.class)
    @DisplayName("save: one row for the actor, the counter moves by an atomic +1 only")
    void saveActsAsTheActor(Actor who) {
        UUID actor = actorId(who);
        service.saveQuestion(qid, actor, null);
        ArgumentCaptor<QuestionSave> row = ArgumentCaptor.forClass(QuestionSave.class);
        verify(saveRepository, times(1)).insert(row.capture());
        assertThat(row.getValue().getId().getUserId()).as("the saved-by user").isEqualTo(actor);
        assertThat(row.getValue().getId().getQuestionId()).isEqualTo(qid);
        verify(questionRepository).adjustSaveCount(qid, 1);
        verify(questionRepository, never()).save(any());                         // no whole-entity write that could carry a counter
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Actor.class)
    @DisplayName("unsave removes only the actor's own row; with none there is nothing to remove and no counter moves")
    void unsaveTouchesOnlyTheActorsRow(Actor who) {
        UUID actor = actorId(who);
        when(saveRepository.existsById(argThatIsFor(actor))).thenReturn(true);
        service.unsaveQuestion(qid, actor);
        ArgumentCaptor<QuestionSaveId> id = ArgumentCaptor.forClass(QuestionSaveId.class);
        verify(saveRepository).deleteById(id.capture());
        assertThat(id.getValue().getUserId()).isEqualTo(actor);
        verify(questionRepository).adjustSaveCount(qid, -1);

        // nobody else's save exists for this actor → a second unsave deletes nothing and moves nothing
        reset(saveRepository, questionRepository);
        when(questionRepository.findByIdAndDeletedAtIsNull(qid)).thenReturn(Optional.of(question));
        when(questionRepository.findById(qid)).thenReturn(Optional.of(question));
        when(saveRepository.existsById(any())).thenReturn(false);
        service.unsaveQuestion(qid, actor);
        verify(saveRepository, never()).deleteById(any());
        verify(questionRepository, never()).adjustSaveCount(any(), anyLong());
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Actor.class)
    @DisplayName("react: one LIKE row for the actor, the answer's counter moves by an atomic +1 only")
    void reactActsAsTheActor(Actor who) {
        UUID actor = actorId(who);
        service.reactToAnswer(qid, aid, new ReactToAnswerRequest(), actor);
        ArgumentCaptor<AnswerReaction> row = ArgumentCaptor.forClass(AnswerReaction.class);
        verify(reactionRepository, times(1)).insert(row.capture());
        assertThat(row.getValue().getId().getUserId()).isEqualTo(actor);
        assertThat(row.getValue().getId().getAnswerId()).isEqualTo(aid);
        verify(answerRepository).updateReactionCount(aid, 1);
        verify(answerRepository, never()).save(any());
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Actor.class)
    @DisplayName("removing a reaction deletes only the actor's own row; someone else's like is never reachable")
    void removeReactionTouchesOnlyTheActorsRow(Actor who) {
        UUID actor = actorId(who);
        AnswerReaction mine = AnswerReaction.builder().id(new ak.dev.nibras.app.qna.entity.AnswerReactionId(aid, actor))
                .reactionType(ak.dev.nibras.app.qna.enums.AnswerReactionType.LIKE).build();
        when(reactionRepository.findByAnswerIdAndUserId(aid, actor)).thenReturn(Optional.of(mine));
        service.removeAnswerReaction(qid, aid, actor);
        verify(reactionRepository).delete(mine);
        verify(reactionRepository, never()).deleteAllByAnswerId(any());          // the bulk delete is for removing an answer, not a reaction
        verify(answerRepository).updateReactionCount(aid, -1);

        // the actor has no like on it (other members do): nothing is deleted and no counter moves
        reset(reactionRepository, answerRepository);
        when(answerRepository.findByIdAndQuestionIdAndDeletedAtIsNull(aid, qid)).thenReturn(Optional.of(answer));
        when(answerRepository.findById(aid)).thenReturn(Optional.of(answer));
        when(reactionRepository.findByAnswerIdAndUserId(any(), any())).thenReturn(Optional.empty());
        service.removeAnswerReaction(qid, aid, actor);
        verify(reactionRepository, never()).delete(any());
        verify(answerRepository, never()).updateReactionCount(any(), anyLong());
    }

    private static QuestionSaveId argThatIsFor(UUID user) {
        return org.mockito.ArgumentMatchers.argThat(id -> id != null && user.equals(id.getUserId()));
    }
}
