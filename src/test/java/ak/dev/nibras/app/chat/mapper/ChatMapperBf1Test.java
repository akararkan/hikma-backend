package ak.dev.nibras.app.chat.mapper;

import ak.dev.nibras.app.chat.attachments.ChatMediaProperties;
import ak.dev.nibras.app.chat.cassandra.entity.MediaRef;
import ak.dev.nibras.app.chat.dto.response.ConversationResponse;
import ak.dev.nibras.app.chat.dto.response.MediaRefResponse;
import ak.dev.nibras.app.chat.entity.Conversation;
import ak.dev.nibras.app.chat.entity.ConversationMember;
import ak.dev.nibras.app.chat.entity.ConversationMemberId;
import ak.dev.nibras.app.chat.enums.ConversationType;
import ak.dev.nibras.app.chat.enums.MemberRole;
import ak.dev.nibras.app.chat.enums.MemberStatus;
import ak.dev.nibras.app.media.service.MediaSignedUrlService;
import ak.dev.nibras.app.research.service.S3StorageService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

/** BF1: media refs carry their attachment id, view-once refs carry no address, conversations carry mention jumps. */
class ChatMapperBf1Test {

    ChatMapper mapper = new ChatMapper(mock(S3StorageService.class), new ObjectMapper(), mock(MediaSignedUrlService.class),
            new ChatMediaProperties());

    @Test
    void mediaCarriesTheAttachmentId() {
        UUID att = UUID.randomUUID();
        MediaRefResponse r = mapper.toMediaRef(MediaRef.builder().kind("VOICE").storageKey("chat/voice/x.m4a")
                .url("/api/v1/media/chat/voice/x.m4a").durationMs(4200).waveform("AAEC").attachmentId(att).build());
        assertEquals(att, r.attachmentId());
        assertEquals("/api/v1/media/chat/voice/x.m4a", r.url());
        assertNull(r.viewOnce());
    }

    @Test
    void aViewOnceRefIsNeverAddressable() {
        MediaRefResponse r = mapper.toMediaRef(MediaRef.builder().kind("IMAGE").storageKey("media/p.jpg").url("/api/v1/media/media/p.jpg")
                .thumbnailKey("media/p_t.jpg").thumbnailUrl("/t").fileName("p.jpg").attachmentId(UUID.randomUUID()).viewOnce(true).build());
        assertEquals(Boolean.TRUE, r.viewOnce());
        assertNull(r.storageKey());
        assertNull(r.url());
        assertNull(r.thumbnailKey());
        assertNull(r.thumbnailUrl());
        assertNull(r.fileName());
    }

    @Test
    void conversationsCarryMentionsAndJumpTargets() {
        UUID cid = UUID.randomUUID(), me = UUID.randomUUID();
        Conversation c = Conversation.builder().id(cid).type(ConversationType.GROUP).ownerId(me).memberCount(3).lastMessageId(500L).build();
        ConversationMember m = ConversationMember.builder().id(new ConversationMemberId(cid, me)).role(MemberRole.MEMBER)
                .status(MemberStatus.ACTIVE).lastReadMessageId(420L).mentionsOnly(true).mentionCount(2).firstMentionMessageId(450L).build();
        ConversationResponse r = mapper.toConversation(c, m, null);
        assertTrue(r.mentionsOnly());
        assertEquals(2, r.unreadMentionCount());
        assertEquals(450L, r.firstUnreadMentionMessageId());
        assertEquals(420L, r.jumpToUnreadAfterMessageId());

        m.setLastReadMessageId(500L);
        m.setMentionCount(0);
        ConversationResponse read = mapper.toConversation(c, m, null);
        assertNull(read.jumpToUnreadAfterMessageId(), "nothing unread, nothing to jump to");
        assertNull(read.firstUnreadMentionMessageId());
        assertEquals(0, read.unreadMentionCount());
    }

    // ── 035: the list shows the newest message even when it was deleted ──

    private Conversation dm(UUID cid, UUID sender, String preview, boolean deleted) {
        return Conversation.builder().id(cid).type(ConversationType.DIRECT).memberCount(2).lastMessageId(900L)
                .lastMessagePreview(preview).lastMessageSenderId(sender).lastMessageDeleted(deleted).build();
    }

    private ConversationMember member(UUID cid, UUID user) {
        return ConversationMember.builder().id(new ConversationMemberId(cid, user)).role(MemberRole.MEMBER)
                .status(MemberStatus.ACTIVE).lastReadMessageId(900L).build();
    }

    @Test
    void aMessageDeletedForEveryoneStaysTheNewestAndSaysSo() {
        UUID cid = UUID.randomUUID(), me = UUID.randomUUID(), peer = UUID.randomUUID();
        ConversationResponse r = mapper.toConversation(dm(cid, peer, "Message deleted", true), member(cid, me), null);
        assertEquals(900L, r.lastMessageId());
        assertEquals("Message deleted", r.lastMessagePreview());
        assertEquals(peer, r.lastMessageSenderId());
        assertTrue(r.lastMessageDeleted());
        assertFalse(r.lastMessageDeletedForMe());
    }

    @Test
    void aMessageIDeletedForMyselfIsShownAsDeletedAndItsTextNeverQuoted() {
        UUID cid = UUID.randomUUID(), me = UUID.randomUUID();
        ConversationResponse r = mapper.toConversation(dm(cid, me, "secret plan", false), member(cid, me), null,
                null, null, true, true);
        assertEquals(900L, r.lastMessageId(), "still the newest message");
        assertEquals("Message deleted", r.lastMessagePreview());
        assertTrue(r.lastMessageDeletedForMe());
        assertFalse(r.lastMessageDeleted(), "everyone else still sees it");
    }

    @Test
    void aBroadcastPayloadNeverCarriesOneViewersDeleteForMe() {
        UUID cid = UUID.randomUUID(), me = UUID.randomUUID();
        ConversationResponse r = mapper.toConversation(dm(cid, me, "hello", false), member(cid, me), null,
                null, null, false, true);
        assertEquals("hello", r.lastMessagePreview());
        assertFalse(r.lastMessageDeletedForMe());
    }

    @Test
    void aClearedChatNamesNoSenderAndNoDeletedState() {
        UUID cid = UUID.randomUUID(), me = UUID.randomUUID();
        ConversationMember m = member(cid, me);
        m.setClearedBeforeMessageId(900L);
        ConversationResponse r = mapper.toConversation(dm(cid, me, "Message deleted", true), m, null);
        assertNull(r.lastMessagePreview());
        assertNull(r.lastMessageSenderId());
        assertFalse(r.lastMessageDeleted());
    }
}
