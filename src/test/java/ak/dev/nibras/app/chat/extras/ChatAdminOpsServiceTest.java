package ak.dev.nibras.app.chat.extras;

import ak.dev.nibras.app.chat.attachments.AttachmentKind;
import ak.dev.nibras.app.chat.attachments.AttachmentState;
import ak.dev.nibras.app.chat.attachments.ChatAttachment;
import ak.dev.nibras.app.chat.attachments.ChatAttachmentLane;
import ak.dev.nibras.app.chat.attachments.ChatAttachmentStore;
import ak.dev.nibras.app.chat.attachments.ChatMediaProperties;
import ak.dev.nibras.app.chat.entity.Conversation;
import ak.dev.nibras.app.chat.group.GroupProperties;
import ak.dev.nibras.app.chat.group.GroupStore;
import ak.dev.nibras.app.chat.location.LiveLocationService;
import ak.dev.nibras.app.chat.realtime.ChatRealtimeBroadcaster;
import ak.dev.nibras.app.chat.realtime.ChatRealtimeEvent;
import ak.dev.nibras.app.chat.realtime.ChatRealtimeEventType;
import ak.dev.nibras.app.chat.repository.ConversationMemberRepository;
import ak.dev.nibras.app.chat.repository.ConversationRepository;
import ak.dev.nibras.app.common.exception.BadRequestException;
import ak.dev.nibras.app.common.exception.ResourceNotFoundException;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** BF1: the admin chat operations — reasons required, members told, nothing private returned. */
class ChatAdminOpsServiceTest {

    LiveLocationService live = mock(LiveLocationService.class);
    ChatAttachmentStore attachments = mock(ChatAttachmentStore.class);
    ConversationRepository conversations = mock(ConversationRepository.class);
    ConversationMemberRepository members = mock(ConversationMemberRepository.class);
    GroupStore groupStore = mock(GroupStore.class);
    ChatRealtimeBroadcaster broadcaster = mock(ChatRealtimeBroadcaster.class);
    GroupProperties groupProps = new GroupProperties();
    ChatAdminOpsService ops = new ChatAdminOpsService(live, attachments, conversations, members, groupStore, broadcaster,
            new ChatMediaProperties(), groupProps, new ChatExtrasProperties(), mock(ChatAttachmentLane.class),
            mock(NamedParameterJdbcTemplate.class));
    final UUID id = UUID.randomUUID(), conv = UUID.randomUUID(), admin = UUID.randomUUID();

    private ChatAttachment row() {
        return new ChatAttachment(id, UUID.randomUUID(), conv, 55L, AttachmentKind.FILE, AttachmentState.READY, "a.pdf",
                "application/pdf", 1L, 1L, null, "media/a.pdf", null, null, null, null, null, false, null, null, null, "CLEAN",
                null, 0, true, null, null, null, null);
    }

    @Test
    void aTakeDownNeedsAReasonAndTellsTheConversation() {
        assertThrows(BadRequestException.class, () -> ops.takeDown(id, admin, " "));
        when(attachments.find(id)).thenReturn(Optional.of(row()));
        when(attachments.takeDown(id, admin, "illegal content")).thenReturn(true);
        when(members.findReadableMemberIds(conv)).thenReturn(List.of(UUID.randomUUID()));
        assertTrue(ops.takeDown(id, admin, "  illegal content "));
        ArgumentCaptor<ChatRealtimeEvent> evt = ArgumentCaptor.forClass(ChatRealtimeEvent.class);
        verify(broadcaster).broadcast(any(), evt.capture());
        assertEquals(ChatRealtimeEventType.ATTACHMENT_TAKEN_DOWN, evt.getValue().getEventType());
        assertEquals(55L, evt.getValue().getMessageId());
    }

    @Test
    void anUnknownFileIs404() {
        when(attachments.find(id)).thenReturn(Optional.empty());
        assertThrows(ResourceNotFoundException.class, () -> ops.takeDown(id, admin, "x"));
        assertThrows(ResourceNotFoundException.class, () -> ops.attachment(id));
    }

    @Test
    void attachmentMetadataNeverCarriesAnAddress() {
        when(attachments.find(id)).thenReturn(Optional.of(row()));
        var m = ops.attachment(id);
        assertFalse(m.toString().contains("media/a.pdf"), "no storage key / URL in the admin view");
        assertEquals("CLEAN", m.get("scanResult"));
    }

    @Test
    void liveLocationStopsDelegateWithTheRevokedReason() {
        when(live.endAll(admin, "REVOKED")).thenReturn(2);
        assertEquals(2, ops.stopLiveForUser(admin));
        when(conversations.findById(conv)).thenReturn(Optional.of(Conversation.builder().id(conv).build()));
        when(live.revokeConversation(conv)).thenReturn(3);
        assertEquals(3, ops.stopLiveForConversation(conv));
        assertThrows(ResourceNotFoundException.class, () -> ops.stopLiveForConversation(UUID.randomUUID()));
    }

    @Test
    void groupAuditIsBoundedToTheRetentionWindow() {
        when(conversations.findById(conv)).thenReturn(Optional.of(Conversation.builder().id(conv).build()));
        ops.groupAudit(conv, null, 10_000);
        ArgumentCaptor<LocalDateTime> since = ArgumentCaptor.forClass(LocalDateTime.class);
        verify(groupStore).auditPage(eq(conv), isNull(), eq(200), since.capture());
        assertTrue(since.getValue().isBefore(LocalDateTime.now().minusDays(groupProps.getAuditRetentionDays() - 1)));
    }

    @Test
    void configListsEveryFeatureSwitch() {
        var c = ops.config();
        assertTrue(c.keySet().containsAll(List.of("media", "groups", "extras", "workerLane")));
    }
}
