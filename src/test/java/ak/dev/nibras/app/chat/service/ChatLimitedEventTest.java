package ak.dev.nibras.app.chat.service;

import ak.dev.nibras.app.chat.cassandra.entity.MessageByIdEntity;
import ak.dev.nibras.app.chat.cassandra.repository.MessageByConversationRepository;
import ak.dev.nibras.app.chat.cassandra.repository.MessageByIdRepository;
import ak.dev.nibras.app.chat.entity.Conversation;
import ak.dev.nibras.app.chat.enums.ConversationType;
import ak.dev.nibras.app.chat.group.GroupProperties;
import ak.dev.nibras.app.chat.realtime.ChatRealtimeBroadcaster;
import ak.dev.nibras.app.chat.realtime.ChatRealtimeEvent;
import ak.dev.nibras.app.chat.realtime.ChatRealtimeEventType;
import ak.dev.nibras.app.chat.repository.ConversationMemberRepository;
import ak.dev.nibras.app.chat.repository.ConversationRepository;
import ak.dev.nibras.app.chat.search.service.ChatSearchService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.lang.reflect.Constructor;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * A LATE check limits a message that was already delivered (text moderation v2, wave B): the flag is written in both tables (with a TTL cell for a
 * disappearing conversation, so it expires with the row), the members get {@code message.updated {conversationId, messageId, limited:true}} with no text,
 * the message leaves search and the inbox preview, and only a person can lift it.
 */
class ChatLimitedEventTest {

    final Map<Class<?>, Object> mocks = new HashMap<>();
    MessageService svc;
    final UUID cid = UUID.randomUUID(), sender = UUID.randomUUID(), member = UUID.randomUUID();
    final long messageId = 777L;

    @SuppressWarnings("unchecked") <T> T m(Class<T> type) { return (T) mocks.get(type); }

    @BeforeEach
    void setUp() throws Exception {
        Constructor<?> c = MessageService.class.getDeclaredConstructors()[0];
        Object[] args = new Object[c.getParameterCount()];
        Class<?>[] types = c.getParameterTypes();
        for (int i = 0; i < types.length; i++) {
            Object arg = types[i] == GroupProperties.class ? new GroupProperties() : mock(types[i]);
            mocks.put(types[i], arg);
            args[i] = arg;
        }
        c.setAccessible(true);
        svc = (MessageService) c.newInstance(args);
        when(m(ConversationMemberRepository.class).findReadableMemberIds(cid)).thenReturn(List.of(sender, member));
    }

    private MessageByIdEntity stored(Boolean limited) {
        MessageByIdEntity e = MessageByIdEntity.builder().messageId(messageId).conversationId(cid).bucket(3).senderId(sender).type("TEXT")
                .body("some body").deleted(false).createdAt(Instant.now().minusSeconds(60)).limited(limited).build();
        when(m(MessageByIdRepository.class).findById(messageId)).thenReturn(Optional.of(e));
        return e;
    }

    private void conversation(int disappearingSeconds) {
        Conversation c = Conversation.builder().id(cid).type(ConversationType.DIRECT).memberCount(2).disappearingSeconds(disappearingSeconds).build();
        when(m(ConversationRepository.class).findById(cid)).thenReturn(Optional.of(c));
    }

    @Test
    void aLateLimitWritesBothTablesTellsTheMembersWithNoTextAndLeavesSearch() {
        conversation(0);
        stored(null);
        assertThat(svc.limitDelivered(messageId)).isTrue();

        verify(m(MessageByConversationRepository.class)).setLimited(cid, 3, messageId, Boolean.TRUE);
        verify(m(MessageByIdRepository.class)).setLimited(messageId, Boolean.TRUE);
        verify(m(ChatSearchService.class)).deleteAsync(messageId);
        ArgumentCaptor<ChatRealtimeEvent> ev = ArgumentCaptor.forClass(ChatRealtimeEvent.class);
        verify(m(ChatRealtimeBroadcaster.class)).broadcast(eq(List.of(sender, member)), ev.capture());
        ChatRealtimeEvent e = ev.getValue();
        assertThat(e.getEventType()).isEqualTo(ChatRealtimeEventType.MESSAGE_UPDATED);
        assertThat(e.getEventType().wire()).isEqualTo("message.updated");
        assertThat(e.getConversationId()).isEqualTo(cid);
        assertThat(e.getMessageId()).isEqualTo(messageId);
        assertThat(e.getLimited()).isTrue();
        assertThat(e.getBody()).as("no text in the event").isNull();
        assertThat(e.getMessage()).isNull();
    }

    @Test
    void aDisappearingMessageGetsTheFlagWithATtlSoItExpiresWithItsRow() {
        conversation(3600);
        stored(null);
        assertThat(svc.limitDelivered(messageId)).isTrue();
        ArgumentCaptor<Integer> ttl = ArgumentCaptor.forClass(Integer.class);
        verify(m(MessageByConversationRepository.class)).setLimitedWithTtl(eq(cid), eq(3), eq(messageId), ttl.capture());
        verify(m(MessageByIdRepository.class)).setLimitedWithTtl(eq(messageId), anyInt());
        assertThat(ttl.getValue()).isBetween(1, 3600);
        verify(m(MessageByConversationRepository.class), never()).setLimited(any(), anyInt(), anyLong(), any());
    }

    @Test
    void anAlreadyLimitedOrDeletedMessageIsLeftAlone() {
        conversation(0);
        stored(Boolean.TRUE);
        assertThat(svc.limitDelivered(messageId)).isFalse();
        MessageByIdEntity deleted = stored(null);
        deleted.setDeleted(true);
        assertThat(svc.limitDelivered(messageId)).isFalse();
        assertThat(svc.limitDelivered(999L)).as("unknown id").isFalse();
        verify(m(ChatRealtimeBroadcaster.class), never()).broadcast(any(), any());
    }

    @Test
    void onlyAnOverturnClearsItAndTheEventSaysFalse() {
        conversation(0);
        stored(Boolean.TRUE);
        assertThat(svc.unlimit(messageId)).isTrue();
        verify(m(MessageByConversationRepository.class)).setLimited(cid, 3, messageId, null);
        verify(m(MessageByIdRepository.class)).setLimited(messageId, null);
        ArgumentCaptor<ChatRealtimeEvent> ev = ArgumentCaptor.forClass(ChatRealtimeEvent.class);
        verify(m(ChatRealtimeBroadcaster.class)).broadcast(any(), ev.capture());
        assertThat(ev.getValue().getLimited()).isFalse();
        stored(null);
        assertThat(svc.unlimit(messageId)).as("nothing to clear").isFalse();
    }

    @Test
    void aChildSafetyTakedownUsesTheSameTombstoneAsTheChatApplierAndTellsTheMembers() {
        conversation(0);
        stored(null);
        assertThat(svc.tombstoneDelivered(messageId)).isTrue();
        verify(m(MessageByConversationRepository.class)).tombstone(cid, 3, messageId);
        verify(m(MessageByIdRepository.class)).tombstone(messageId);
        verify(m(ChatSearchService.class)).deleteAsync(messageId);
        ArgumentCaptor<ChatRealtimeEvent> ev = ArgumentCaptor.forClass(ChatRealtimeEvent.class);
        verify(m(ChatRealtimeBroadcaster.class)).broadcast(any(), ev.capture());
        assertThat(ev.getValue().getEventType()).isEqualTo(ChatRealtimeEventType.MESSAGE_DELETED);
    }
}
