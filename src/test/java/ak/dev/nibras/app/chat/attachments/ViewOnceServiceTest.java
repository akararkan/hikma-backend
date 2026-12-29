package ak.dev.nibras.app.chat.attachments;

import ak.dev.nibras.app.chat.entity.Conversation;
import ak.dev.nibras.app.chat.entity.ConversationMember;
import ak.dev.nibras.app.chat.enums.SendDecision;
import ak.dev.nibras.app.chat.extras.ChatExtrasProperties;
import ak.dev.nibras.app.chat.realtime.ChatRealtimeBroadcaster;
import ak.dev.nibras.app.chat.realtime.ChatRealtimeEvent;
import ak.dev.nibras.app.chat.realtime.ChatRealtimeEventType;
import ak.dev.nibras.app.chat.repository.ConversationMemberRepository;
import ak.dev.nibras.app.common.exception.AppException;
import ak.dev.nibras.app.common.exception.BadRequestException;
import ak.dev.nibras.app.common.exception.ResourceNotFoundException;
import ak.dev.nibras.app.research.service.S3StorageService;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** BF1: view-once photos / voice — one open per recipient, never addressable from the message, retired when done. */
class ViewOnceServiceTest {

    ChatExtrasProperties extras = new ChatExtrasProperties();
    ChatMediaProperties media = new ChatMediaProperties();
    ChatAttachmentStore store = mock(ChatAttachmentStore.class);
    ChatMembershipGuard guard = mock(ChatMembershipGuard.class);
    ConversationMemberRepository members = mock(ConversationMemberRepository.class);
    S3StorageService storage = mock(S3StorageService.class);
    ChatRealtimeBroadcaster broadcaster = mock(ChatRealtimeBroadcaster.class);
    final Instant now = Instant.parse("2026-12-20T10:00:00Z");
    ViewOnceService svc;

    final UUID sender = UUID.randomUUID(), recipient = UUID.randomUUID(), conv = UUID.randomUUID();

    @BeforeEach
    void setUp() {
        svc = new ViewOnceService(extras, media, store, guard, members, storage, broadcaster, new SimpleMeterRegistry(),
                Clock.fixed(now, ZoneOffset.UTC));
        when(storage.getPreSignedUrl(anyString(), anyInt())).thenAnswer(i -> "https://r2.example/" + i.getArgument(0) + "?sig");
    }

    private ChatAttachment att(UUID id, AttachmentKind kind, AttachmentState state, boolean viewOnce, Long messageId, Instant expires) {
        return new ChatAttachment(id, sender, conv, messageId, kind, state, "p.jpg", "image/jpeg", 100L, 100L, null,
                "media/" + id + ".jpg", null, null, null, null, null, false, 10, 10, null, null, null, 0, false,
                null, null, null, null, viewOnce, expires == null ? null : OffsetDateTime.ofInstant(expires, ZoneOffset.UTC));
    }

    private ChatMembershipGuard.Access access(SendDecision d) {
        return new ChatMembershipGuard.Access(mock(Conversation.class), mock(ConversationMember.class), d, recipient);
    }

    // ── prepare ─────────────────────────────────────────────────────────────

    @Test
    void onlyOnePhotoOrVoiceMayBeSentAsViewOnce() {
        UUID a = UUID.randomUUID(), b = UUID.randomUUID();
        ChatAttachment img = att(a, AttachmentKind.IMAGE, AttachmentState.READY, false, null, null);
        ChatAttachment img2 = att(b, AttachmentKind.IMAGE, AttachmentState.READY, false, null, null);
        ChatAttachment file = att(b, AttachmentKind.FILE, AttachmentState.READY, false, null, null);
        assertEquals("VIEW_ONCE_KIND", assertThrows(BadRequestException.class, () -> svc.prepare(sender, conv, List.of(img, img2))).getErrorCode());
        assertEquals("VIEW_ONCE_KIND", assertThrows(BadRequestException.class, () -> svc.prepare(sender, conv, List.of(file))).getErrorCode());
        assertEquals("VIEW_ONCE_KIND", assertThrows(BadRequestException.class, () -> svc.prepare(sender, conv, List.of())).getErrorCode());
        verify(store, never()).markViewOnce(any(), any(), any());
    }

    @Test
    void notInAMessageRequest() {
        UUID a = UUID.randomUUID();
        when(guard.requireSender(conv, sender)).thenReturn(access(SendDecision.ROUTE_TO_REQUEST));
        BadRequestException e = assertThrows(BadRequestException.class,
                () -> svc.prepare(sender, conv, List.of(att(a, AttachmentKind.IMAGE, AttachmentState.READY, false, null, null))));
        assertEquals("VIEW_ONCE_NOT_IN_REQUESTS", e.getErrorCode());
    }

    @Test
    void prepareMarksTheRowWithTheOpenWindowAndMovesItPrivate() {
        UUID a = UUID.randomUUID();
        ChatAttachment row = att(a, AttachmentKind.VOICE, AttachmentState.READY, false, null, null);
        when(guard.requireSender(conv, sender)).thenReturn(access(SendDecision.ALLOW));
        when(store.markViewOnce(eq(List.of(a)), eq(sender), any())).thenReturn(1);
        when(storage.supportsObjectMove()).thenReturn(true);
        when(store.moveKey(eq(a), eq(row.storageKey()), anyString())).thenReturn(true);
        when(store.find(a)).thenReturn(Optional.of(att(a, AttachmentKind.VOICE, AttachmentState.READY, true, null, now.plusSeconds(1))));

        List<ChatAttachment> out = svc.prepare(sender, conv, List.of(row));

        ArgumentCaptor<Instant> exp = ArgumentCaptor.forClass(Instant.class);
        verify(store).markViewOnce(eq(List.of(a)), eq(sender), exp.capture());
        assertEquals(now.plus(java.time.Duration.ofDays(14)), exp.getValue());
        verify(storage).copyObject(eq(row.storageKey()), startsWith("chat-private/view-once/" + a));
        verify(storage).delete(row.storageKey());
        assertTrue(out.get(0).viewOnce());
    }

    @Test
    void aStorageThatCannotMoveKeepsTheKeyButNeverFails() {
        UUID a = UUID.randomUUID();
        ChatAttachment row = att(a, AttachmentKind.IMAGE, AttachmentState.READY, false, null, null);
        when(guard.requireSender(conv, sender)).thenReturn(access(SendDecision.ALLOW));
        when(store.markViewOnce(any(), any(), any())).thenReturn(1);
        when(storage.supportsObjectMove()).thenReturn(false);
        when(store.find(a)).thenReturn(Optional.of(row));
        svc.prepare(sender, conv, List.of(row));
        verify(storage, never()).copyObject(anyString(), anyString());
        verify(storage, never()).delete(anyString());
    }

    @Test
    void switchedOffAnswersFeatureDisabled() {
        extras.getViewOnce().setEnabled(false);
        AppException e = assertThrows(AppException.class, () -> svc.prepare(sender, conv, List.of()));
        assertEquals(ChatFeature.CODE, e.getErrorCode());
    }

    // ── open ────────────────────────────────────────────────────────────────

    private UUID sent(boolean viewOnce, AttachmentState state, Instant expires) {
        UUID a = UUID.randomUUID();
        when(store.find(a)).thenReturn(Optional.of(att(a, AttachmentKind.IMAGE, state, viewOnce, 77L, expires)));
        return a;
    }

    @Test
    void aRecipientOpensOnceAndGetsOneShortLivedUrl() {
        UUID a = sent(true, AttachmentState.READY, now.plusSeconds(3600));
        when(guard.canView(conv, recipient)).thenReturn(true);
        when(store.recordViewOnceOpen(a, recipient)).thenReturn(true, false);
        when(members.findActiveMemberIds(conv)).thenReturn(List.of(sender, recipient, UUID.randomUUID()));
        when(store.openCounts(List.of(a))).thenReturn(Map.of(a, 1));

        ViewOnceService.OpenResult r = svc.open(recipient, a);
        assertTrue(r.url().startsWith("https://r2.example/media/"));
        assertEquals(now.plusSeconds(60), r.expiresAt());
        verify(storage).getPreSignedUrl(anyString(), eq(1));
        ArgumentCaptor<ChatRealtimeEvent> evt = ArgumentCaptor.forClass(ChatRealtimeEvent.class);
        verify(broadcaster).broadcastTo(eq(sender), evt.capture());
        assertEquals(ChatRealtimeEventType.VIEW_ONCE_OPENED, evt.getValue().getEventType());
        assertEquals(false, evt.getValue().getPayload().get("allOpened"));
        verify(store, never()).markDeleted(any(), any());                     // one of two recipients only

        AppException again = assertThrows(AppException.class, () -> svc.open(recipient, a));
        assertEquals("VIEW_ONCE_ALREADY_OPENED", again.getErrorCode());
        assertEquals(410, again.getStatus().value());
    }

    @Test
    void whenEveryRecipientOpenedItTheFileIsRetired() {
        UUID a = sent(true, AttachmentState.READY, now.plusSeconds(3600));
        when(guard.canView(conv, recipient)).thenReturn(true);
        when(store.recordViewOnceOpen(a, recipient)).thenReturn(true);
        when(members.findActiveMemberIds(conv)).thenReturn(List.of(sender, recipient));
        when(store.openCounts(List.of(a))).thenReturn(Map.of(a, 1));
        when(store.markDeleted(eq(a), any())).thenReturn(true);
        svc.open(recipient, a);
        verify(store).markDeleted(eq(a), eq(now.plus(java.time.Duration.ofMinutes(media.getAttachments().getPurgeDelayMinutes()))));
    }

    @Test
    void theSenderCannotOpenIt() {
        UUID a = sent(true, AttachmentState.READY, now.plusSeconds(3600));
        when(guard.canView(conv, sender)).thenReturn(true);
        assertEquals("VIEW_ONCE_SENDER", assertThrows(AppException.class, () -> svc.open(sender, a)).getErrorCode());
        verify(store, never()).recordViewOnceOpen(any(), any());
    }

    @Test
    void aNonMemberOrARemovedMemberGetsANeutral404() {
        UUID a = sent(true, AttachmentState.READY, now.plusSeconds(3600));
        when(guard.canView(conv, recipient)).thenReturn(false);
        assertThrows(ResourceNotFoundException.class, () -> svc.open(recipient, a));
        verify(store, never()).recordViewOnceOpen(any(), any());
    }

    @Test
    void anOrdinaryAttachmentIsNotOpenableHere() {
        UUID a = sent(false, AttachmentState.READY, null);
        when(guard.canView(conv, recipient)).thenReturn(true);
        assertThrows(ResourceNotFoundException.class, () -> svc.open(recipient, a));
    }

    @Test
    void expiredOrDeletedIsGone() {
        UUID late = sent(true, AttachmentState.READY, now.minusSeconds(1));
        UUID deleted = sent(true, AttachmentState.DELETED, now.plusSeconds(3600));
        when(guard.canView(eq(conv), any())).thenReturn(true);
        assertEquals("VIEW_ONCE_EXPIRED", assertThrows(AppException.class, () -> svc.open(recipient, late)).getErrorCode());
        assertEquals("VIEW_ONCE_EXPIRED", assertThrows(AppException.class, () -> svc.open(recipient, deleted)).getErrorCode());
        verify(store, never()).recordViewOnceOpen(any(), any());
    }

    // ── status ──────────────────────────────────────────────────────────────

    @Test
    void statusPerViewer() {
        UUID mineSent = UUID.randomUUID(), opened = UUID.randomUUID(), fresh = UUID.randomUUID(), expired = UUID.randomUUID();
        ChatAttachment a1 = att(mineSent, AttachmentKind.IMAGE, AttachmentState.READY, true, 1L, now.plusSeconds(60));
        ChatAttachment a2 = att(opened, AttachmentKind.IMAGE, AttachmentState.READY, true, 2L, now.plusSeconds(60));
        ChatAttachment a3 = att(fresh, AttachmentKind.VOICE, AttachmentState.READY, true, 3L, now.plusSeconds(60));
        ChatAttachment a4 = att(expired, AttachmentKind.IMAGE, AttachmentState.READY, true, 4L, now.minusSeconds(60));
        ChatAttachment plain = att(UUID.randomUUID(), AttachmentKind.IMAGE, AttachmentState.READY, false, 5L, null);
        when(store.openedBy(eq(recipient), any())).thenReturn(Set.of(opened));
        Map<UUID, String> r = svc.statusFor(recipient, List.of(a2, a3, a4, plain));
        assertEquals("OPENED", r.get(opened));
        assertEquals("AVAILABLE", r.get(fresh));
        assertEquals("EXPIRED", r.get(expired));
        assertFalse(r.containsKey(plain.id()));

        when(store.openedBy(eq(sender), any())).thenReturn(Set.of());
        when(store.openCounts(List.of(mineSent))).thenReturn(Map.of());
        assertEquals("SENT", svc.statusFor(sender, List.of(a1)).get(mineSent));
        when(store.openCounts(List.of(mineSent))).thenReturn(Map.of(mineSent, 2));
        assertEquals("OPENED", svc.statusFor(sender, List.of(a1)).get(mineSent));
    }

    @Test
    void theSweepRetiresExpiredOnes() {
        UUID a = UUID.randomUUID();
        when(store.findViewOnceExpired(eq(now), anyInt())).thenReturn(List.of(att(a, AttachmentKind.IMAGE, AttachmentState.READY, true, 1L, now.minusSeconds(1))));
        when(store.markDeleted(eq(a), any())).thenReturn(true);
        svc.sweepExpired();
        verify(store).markDeleted(eq(a), any());
    }
}
