package ak.dev.nibras.app.chat.service;

import ak.dev.nibras.app.chat.dto.request.ScheduleMessageRequest;
import ak.dev.nibras.app.chat.entity.Conversation;
import ak.dev.nibras.app.chat.entity.ConversationMember;
import ak.dev.nibras.app.chat.entity.ConversationMemberId;
import ak.dev.nibras.app.chat.entity.ScheduledMessage;
import ak.dev.nibras.app.chat.enums.MemberRole;
import ak.dev.nibras.app.chat.enums.MemberStatus;
import ak.dev.nibras.app.chat.enums.ScheduledMessageStatus;
import ak.dev.nibras.app.chat.extras.ChatExtrasProperties;
import ak.dev.nibras.app.chat.repository.ConversationMemberRepository;
import ak.dev.nibras.app.chat.repository.ConversationRepository;
import ak.dev.nibras.app.chat.repository.ScheduledMessageRepository;
import ak.dev.nibras.app.common.exception.BadRequestException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/** BF1: scheduled messages get a horizon and a per-user cap, and a cross-chat list. */
class ScheduledMessageLimitsTest {

    ScheduledMessageRepository repo = mock(ScheduledMessageRepository.class);
    ConversationRepository conversations = mock(ConversationRepository.class);
    ConversationMemberRepository members = mock(ConversationMemberRepository.class);
    ScheduledMessageService svc = new ScheduledMessageService(repo, conversations, members, mock(MessageService.class));
    ChatExtrasProperties extras = new ChatExtrasProperties();
    final UUID conv = UUID.randomUUID(), me = UUID.randomUUID();

    @BeforeEach
    void setUp() {
        svc.setExtras(extras);
        when(conversations.findById(conv)).thenReturn(Optional.of(Conversation.builder().id(conv).build()));
        when(members.findMember(conv, me)).thenReturn(Optional.of(ConversationMember.builder()
                .id(new ConversationMemberId(conv, me)).role(MemberRole.MEMBER).status(MemberStatus.ACTIVE).build()));
        when(repo.save(any())).thenAnswer(i -> { ScheduledMessage s = i.getArgument(0); s.setId(UUID.randomUUID()); return s; });
    }

    private ScheduleMessageRequest at(LocalDateTime when) {
        ScheduleMessageRequest r = new ScheduleMessageRequest();
        r.setScheduledAt(when);
        r.setBody("later");
        r.setClientNonce("n-" + UUID.randomUUID());
        return r;
    }

    @Test
    void tooFarAheadIsRefused() {
        extras.getScheduled().setMaxDaysAhead(30);
        assertEquals("SCHEDULED_TOO_FAR", assertThrows(BadRequestException.class,
                () -> svc.schedule(conv, me, at(LocalDateTime.now().plusDays(31)))).getErrorCode());
        assertNotNull(svc.schedule(conv, me, at(LocalDateTime.now().plusDays(29))));
    }

    @Test
    void thePendingCapHolds() {
        extras.getScheduled().setMaxPendingPerUser(2);
        when(repo.countBySenderIdAndStatus(me, ScheduledMessageStatus.PENDING)).thenReturn(2L);
        assertEquals("SCHEDULED_LIMIT", assertThrows(BadRequestException.class,
                () -> svc.schedule(conv, me, at(LocalDateTime.now().plusHours(1)))).getErrorCode());
    }

    @Test
    void theCrossChatListAsksForTheUsersPendingOnly() {
        when(repo.findBySenderIdAndStatusOrderByScheduledAtAsc(me, ScheduledMessageStatus.PENDING)).thenReturn(List.of());
        assertTrue(svc.listAllPending(me).isEmpty());
        verify(repo).findBySenderIdAndStatusOrderByScheduledAtAsc(me, ScheduledMessageStatus.PENDING);
    }
}
