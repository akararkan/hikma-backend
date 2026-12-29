package ak.dev.nibras.app.chat.extras;

import ak.dev.nibras.app.chat.dto.response.ConversationResponse;
import ak.dev.nibras.app.chat.entity.Conversation;
import ak.dev.nibras.app.chat.enums.ConversationType;
import ak.dev.nibras.app.chat.mapper.ChatMapper;
import ak.dev.nibras.app.chat.repository.ConversationMemberRepository;
import ak.dev.nibras.app.chat.repository.ConversationRepository;
import ak.dev.nibras.app.chat.service.ChatConversationFactory;
import ak.dev.nibras.app.common.exception.AppException;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;

import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** BF1: one saved-messages conversation per user, created on first use, race-safe. */
class SavedMessagesServiceTest {

    ChatExtrasProperties props = new ChatExtrasProperties();
    ConversationRepository conversations = mock(ConversationRepository.class);
    ConversationMemberRepository members = mock(ConversationMemberRepository.class);
    ChatConversationFactory factory = mock(ChatConversationFactory.class);
    ChatMapper mapper = mock(ChatMapper.class);
    SavedMessagesService svc = new SavedMessagesService(props, conversations, members, factory, mapper);
    final UUID me = UUID.randomUUID();

    private Conversation saved(UUID id) {
        return Conversation.builder().id(id).type(ConversationType.SAVED).ownerId(me).memberCount(1).build();
    }

    @Test
    void theExistingOneIsReturned() {
        UUID id = UUID.randomUUID();
        when(conversations.findByDirectKey("saved:" + me)).thenReturn(Optional.of(saved(id)));
        ConversationResponse r = mock(ConversationResponse.class);
        when(mapper.toConversation(any(), any(), isNull())).thenReturn(r);
        assertSame(r, svc.getOrCreate(me));
        verify(factory, never()).createSaved(any());
    }

    @Test
    void createdOnFirstUse() {
        UUID id = UUID.randomUUID();
        when(conversations.findByDirectKey("saved:" + me)).thenReturn(Optional.empty());
        when(factory.createSaved(me)).thenReturn(id);
        when(conversations.findById(id)).thenReturn(Optional.of(saved(id)));
        svc.getOrCreate(me);
        verify(factory).createSaved(me);
    }

    @Test
    void aConcurrentCreateIsResolvedByReReading() {
        UUID id = UUID.randomUUID();
        when(conversations.findByDirectKey("saved:" + me)).thenReturn(Optional.empty(), Optional.of(saved(id)));
        when(factory.createSaved(me)).thenThrow(new DataIntegrityViolationException("uk_conversation_direct_key"));
        when(conversations.findById(id)).thenReturn(Optional.of(saved(id)));
        svc.getOrCreate(me);
        verify(conversations).findById(id);
    }

    @Test
    void theKeyIsPerUserAndFitsTheColumn() {
        assertEquals("saved:" + me, ChatConversationFactory.savedKey(me));
        assertTrue(ChatConversationFactory.savedKey(me).length() <= 73);
        assertTrue(ConversationType.SAVED.name().length() <= 8, "conversations.type is varchar(8)");
    }

    @Test
    void switchedOff() {
        props.getSaved().setEnabled(false);
        assertEquals("CHAT_FEATURE_DISABLED", assertThrows(AppException.class, () -> svc.getOrCreate(me)).getErrorCode());
    }
}
