package ak.dev.nibras.app.chat.group;

import ak.dev.nibras.app.chat.cassandra.entity.MessageByIdEntity;
import ak.dev.nibras.app.chat.cassandra.entity.PollVoteByMessageEntity;
import ak.dev.nibras.app.chat.cassandra.repository.MessageByIdRepository;
import ak.dev.nibras.app.chat.cassandra.repository.PollVoteByMessageRepository;
import ak.dev.nibras.app.chat.dto.request.PollCreateDto;
import ak.dev.nibras.app.chat.dto.request.PollVoteRequest;
import ak.dev.nibras.app.chat.entity.Conversation;
import ak.dev.nibras.app.chat.entity.ConversationMember;
import ak.dev.nibras.app.chat.enums.ConversationType;
import ak.dev.nibras.app.chat.enums.MemberRole;
import ak.dev.nibras.app.chat.repository.ConversationMemberRepository;
import ak.dev.nibras.app.chat.repository.ConversationRepository;
import ak.dev.nibras.app.chat.service.PollService;
import ak.dev.nibras.app.common.exception.BadRequestException;
import ak.dev.nibras.app.common.exception.ForbiddenException;
import ak.dev.nibras.app.user.entity.User;
import ak.dev.nibras.app.user.repository.UserRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Constructor;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Poll rules of the group spec: 2–12 options, a deadline, anonymous vs named voting. */
class PollGroupRulesTest {

    final Map<Class<?>, Object> mocks = new HashMap<>();
    final ObjectMapper json = new ObjectMapper().findAndRegisterModules().disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
    GroupProperties props = new GroupProperties();
    PollService svc;
    final UUID cid = UUID.randomUUID(), voter = UUID.randomUUID(), other = UUID.randomUUID();
    final long messageId = 99L;

    @SuppressWarnings("unchecked") <T> T m(Class<T> t) { return (T) mocks.get(t); }

    @BeforeEach
    void setUp() throws Exception {
        Constructor<?> c = PollService.class.getDeclaredConstructors()[0];
        Object[] args = new Object[c.getParameterCount()];
        Class<?>[] types = c.getParameterTypes();
        for (int i = 0; i < types.length; i++) {
            Object a = types[i] == GroupProperties.class ? props : types[i] == ObjectMapper.class ? json : mock(types[i]);
            mocks.put(types[i], a);
            args[i] = a;
        }
        svc = (PollService) c.newInstance(args);
        Conversation group = Conversation.builder().id(cid).type(ConversationType.GROUP).build();
        when(m(ConversationRepository.class).findById(cid)).thenReturn(Optional.of(group));
        ConversationMember cm = ConversationMember.of(group, voter, MemberRole.MEMBER);
        when(m(ConversationMemberRepository.class).findMember(cid, voter)).thenReturn(Optional.of(cm));
    }

    PollCreateDto dto(int options) {
        PollCreateDto d = new PollCreateDto();
        d.setQuestion("Which day?");
        d.setOptions(IntStream.rangeClosed(1, options).mapToObj(i -> "Option " + i).toList());
        return d;
    }

    /** Stores a poll message with the given payload so vote()/voters() can find it. */
    void storePoll(String payloadJson) {
        MessageByIdEntity e = MessageByIdEntity.builder().messageId(messageId).conversationId(cid).bucket(1).senderId(other)
                .type("POLL").poll(payloadJson).deleted(false).createdAt(Instant.now()).build();
        when(m(MessageByIdRepository.class).findById(messageId)).thenReturn(Optional.of(e));
    }

    @Test
    void optionsMustBeBetweenTwoAndTwelve() {
        assertThatCode(() -> svc.validateAndSerialize(dto(2))).doesNotThrowAnyException();
        assertThatCode(() -> svc.validateAndSerialize(dto(12))).doesNotThrowAnyException();
        assertThatThrownBy(() -> svc.validateAndSerialize(dto(13))).isInstanceOf(BadRequestException.class).hasMessageContaining("2 to 12");
        assertThatThrownBy(() -> svc.validateAndSerialize(dto(1))).isInstanceOf(BadRequestException.class);
    }

    @Test
    void theDeadlineMustBeBetweenOneMinuteAndThirtyDaysAway() {
        PollCreateDto past = dto(3); past.setClosesAt(Instant.now().minusSeconds(5));
        PollCreateDto tooSoon = dto(3); tooSoon.setClosesAt(Instant.now().plusSeconds(20));
        PollCreateDto tooFar = dto(3); tooFar.setClosesAt(Instant.now().plusSeconds(31L * 24 * 3600));
        PollCreateDto fine = dto(3); fine.setClosesAt(Instant.now().plusSeconds(2L * 24 * 3600));
        for (PollCreateDto bad : List.of(past, tooSoon, tooFar)) {
            assertThatThrownBy(() -> svc.validateAndSerialize(bad)).isInstanceOf(BadRequestException.class).hasMessageContaining("30 days");
        }
        assertThat(svc.validateAndSerialize(fine)).contains("closesAt");
        assertThat(svc.validateAndSerialize(dto(3))).doesNotContain("\"closesAt\":\"");   // no deadline stored when none is asked for
    }

    @Test
    void aPollWhoseDeadlinePassedRefusesVotesAndRendersClosed() throws Exception {
        PollService.PollPayload expired = new PollService.PollPayload("Q?", List.of("a", "b"), false, true, false, null, null,
                false, null, Instant.now().minusSeconds(30));
        assertThat(expired.isClosed(Instant.now())).isTrue();
        storePoll(json.writeValueAsString(expired));
        PollVoteRequest req = new PollVoteRequest();
        req.setOptionIndexes(List.of(0));
        assertThatThrownBy(() -> svc.vote(messageId, voter, req)).isInstanceOf(BadRequestException.class);
        assertThatThrownBy(() -> svc.retract(messageId, voter)).isInstanceOf(BadRequestException.class);
    }

    @Test
    void anOpenPollWithAFutureDeadlineIsNotClosed() {
        PollService.PollPayload open = new PollService.PollPayload("Q?", List.of("a", "b"), false, true, false, null, null,
                false, null, Instant.now().plusSeconds(3600));
        assertThat(open.isClosed(Instant.now())).isFalse();
        assertThat(open.isClosed(Instant.now().plusSeconds(7200))).isTrue();                 // the same poll, two hours later
        assertThat(new PollService.PollPayload("Q?", List.of("a", "b"), false, true, false, null, null, true, Instant.now(), null)
                .isClosed(Instant.now())).as("explicitly closed").isTrue();
        assertThat(new PollService.PollPayload("Q?", List.of("a", "b"), false, true, false, null, null, false, null, null)
                .isClosed(Instant.now())).as("no deadline").isFalse();
    }

    @Test
    void anonymousPollsNeverRevealWhoVotedForWhat() throws Exception {
        storePoll(json.writeValueAsString(new PollService.PollPayload("Q?", List.of("a", "b"), false, true, false, null, null, false, null, null)));
        assertThatThrownBy(() -> svc.voters(messageId, voter))
                .isInstanceOfSatisfying(ForbiddenException.class, e -> assertThat(e.getErrorCode()).isEqualTo("ANONYMOUS_POLL"));
    }

    @Test
    void namedPollsListVotersPerOption() throws Exception {
        storePoll(json.writeValueAsString(new PollService.PollPayload("Q?", List.of("a", "b", "c"), true, false, false, null, null, false, null, null)));
        UUID second = UUID.randomUUID();
        when(m(PollVoteByMessageRepository.class).findByMessage(messageId)).thenReturn(List.of(
                PollVoteByMessageEntity.builder().messageId(messageId).userId(voter).options(Set.of(0, 2)).build(),
                PollVoteByMessageEntity.builder().messageId(messageId).userId(second).options(Set.of(2)).build()));
        when(m(UserRepository.class).findActiveByIdIn(org.mockito.ArgumentMatchers.anyCollection())).thenReturn(List.of(
                User.builder().id(voter).username("vee").fname("V").lname("X").build(),
                User.builder().id(second).username("sec").fname("S").lname("Y").build()));

        Map<Integer, List<PollService.VoterView>> by = svc.voters(messageId, voter);

        assertThat(by.keySet()).containsExactly(0, 1, 2);
        assertThat(by.get(0)).extracting(PollService.VoterView::username).containsExactly("vee");
        assertThat(by.get(1)).isEmpty();
        assertThat(by.get(2)).extracting(PollService.VoterView::username).containsExactlyInAnyOrder("vee", "sec");
    }

    @Test
    void outsidersCannotSeeVoters() throws Exception {
        storePoll(json.writeValueAsString(new PollService.PollPayload("Q?", List.of("a", "b"), false, false, false, null, null, false, null, null)));
        assertThatThrownBy(() -> svc.voters(messageId, UUID.randomUUID())).isInstanceOf(ForbiddenException.class);
    }
}
