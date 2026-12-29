package ak.dev.nibras.app.chat.attachments;

import ak.dev.nibras.app.chat.entity.Conversation;
import ak.dev.nibras.app.chat.entity.ConversationMember;
import ak.dev.nibras.app.chat.enums.MemberRole;
import ak.dev.nibras.app.chat.enums.MemberStatus;
import ak.dev.nibras.app.chat.enums.SendDecision;
import ak.dev.nibras.app.chat.location.LiveLocationService;
import ak.dev.nibras.app.chat.permission.ChatPermissionEngine;
import ak.dev.nibras.app.chat.repository.ConversationMemberRepository;
import ak.dev.nibras.app.chat.repository.ConversationRepository;
import ak.dev.nibras.app.common.exception.ForbiddenException;
import ak.dev.nibras.app.common.exception.ResourceNotFoundException;
import ak.dev.nibras.app.media.event.MediaEventPublisher;
import ak.dev.nibras.app.research.service.S3StorageService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/** Membership guard, sweeper, lifecycle facade, configuration validation and the proxy's download rule. */
class ChatMediaSupportTest {

    // ── membership guard ────────────────────────────────────────────────────

    ConversationRepository conversations = mock(ConversationRepository.class);
    ConversationMemberRepository members = mock(ConversationMemberRepository.class);
    ChatPermissionEngine engine = mock(ChatPermissionEngine.class);
    ChatMembershipGuard guard;
    final UUID user = UUID.randomUUID(), peer = UUID.randomUUID(), conv = UUID.randomUUID();
    Conversation convo = mock(Conversation.class);

    @BeforeEach
    void setUp() {
        guard = new ChatMembershipGuard(conversations, members, engine);
        when(conversations.findById(conv)).thenReturn(Optional.of(convo));
        when(convo.getDeletedAt()).thenReturn(null);
    }

    private void memberIs(MemberStatus status) {
        ConversationMember m = mock(ConversationMember.class);
        when(m.getStatus()).thenReturn(status);
        when(m.getDeletedAt()).thenReturn(null);
        when(m.getRole()).thenReturn(MemberRole.MEMBER);
        when(members.findMember(conv, user)).thenReturn(Optional.of(m));
    }

    @Test void onlyActiveAndRestrictedMembersMayView() {
        memberIs(MemberStatus.ACTIVE);
        assertThat(guard.canView(conv, user)).isTrue();
        memberIs(MemberStatus.RESTRICTED);
        assertThat(guard.canView(conv, user)).isTrue();
        for (MemberStatus gone : new MemberStatus[] {MemberStatus.LEFT, MemberStatus.REMOVED}) {
            memberIs(gone);
            assertThat(guard.canView(conv, user)).as(gone.name()).isFalse();                    // a removed member loses old files too
        }
        when(members.findMember(conv, user)).thenReturn(Optional.empty());
        assertThat(guard.canView(conv, user)).isFalse();
    }

    @Test void aDeletedConversationIsNotViewable() {
        when(convo.getDeletedAt()).thenReturn(java.time.LocalDateTime.now());
        memberIs(MemberStatus.ACTIVE);
        assertThat(guard.canView(conv, user)).isFalse();
        assertThatThrownBy(() -> guard.requireViewer(conv, user)).isInstanceOf(ResourceNotFoundException.class);
    }

    @Test void aRestrictedMemberCanViewButNotSend() {
        memberIs(MemberStatus.RESTRICTED);
        assertThat(guard.canView(conv, user)).isTrue();
        assertThatThrownBy(() -> guard.requireSender(conv, user)).isInstanceOf(ForbiddenException.class);
    }

    @Test void aBlockedDirectSenderGetsTheNeutralRefusalAndAStrangerIsFlaggedAsARequest() {
        when(convo.isGroup()).thenReturn(false);
        memberIs(MemberStatus.ACTIVE);
        when(members.findActiveMemberIds(conv)).thenReturn(List.of(user, peer));
        when(engine.authorizeDirectSend(user, peer)).thenReturn(SendDecision.DENY);
        assertThatThrownBy(() -> guard.requireSender(conv, user)).isInstanceOfSatisfying(ForbiddenException.class, e -> assertThat(e.getErrorCode()).isEqualTo("BLOCKED"));

        when(engine.authorizeDirectSend(user, peer)).thenReturn(SendDecision.ROUTE_TO_REQUEST);
        assertThat(guard.requireSender(conv, user).inMessageRequest()).isTrue();
        when(engine.authorizeDirectSend(user, peer)).thenReturn(SendDecision.ALLOW);
        assertThat(guard.requireSender(conv, user).inMessageRequest()).isFalse();
    }

    // ── sweeper ─────────────────────────────────────────────────────────────

    ChatAttachmentStore store = mock(ChatAttachmentStore.class);
    ChatMediaProperties props = new ChatMediaProperties();
    ChatAttachmentProcessor processor = mock(ChatAttachmentProcessor.class);
    S3StorageService storage = mock(S3StorageService.class);
    MediaEventPublisher mediaEvents = mock(MediaEventPublisher.class);

    private ChatAttachment row(UUID id, String key, UUID asset) {
        return new ChatAttachment(id, user, conv, 1L, AttachmentKind.FILE, AttachmentState.PROCESSING, "a.pdf", "m", 1L, 1, null, key, null, asset, null, null, null,
                false, null, null, null, null, null, 0, true, OffsetDateTime.now(), OffsetDateTime.now(), null, null);
    }

    @Test void theSweeperRedrivesStuckRowsThenGivesUp() {
        ChatAttachmentSweeper sweeper = new ChatAttachmentSweeper(store, props, processor, storage, mediaEvents);
        UUID a = UUID.randomUUID(), b = UUID.randomUUID();
        when(store.findStuckProcessing(any(), anyInt())).thenReturn(List.of(row(a, "k", null), row(b, "k2", null)));
        when(store.bumpAttempts(a)).thenReturn(1);
        when(store.bumpAttempts(b)).thenReturn(3);                                 // used up
        assertThat(sweeper.sweepStuck()).isEqualTo(2);
        verify(processor).processAsync(a);
        verify(processor, never()).processAsync(b);
        verify(store).markFailed(b, "PROCESSING_TIMEOUT");
    }

    @Test void thePurgeRemovesObjectsExceptThoseAForwardedCopyStillUses() {
        ChatAttachmentSweeper sweeper = new ChatAttachmentSweeper(store, props, processor, storage, mediaEvents);
        UUID plain = UUID.randomUUID(), shared = UUID.randomUUID(), asset = UUID.randomUUID(), assetShared = UUID.randomUUID();
        when(store.findDuePurge(any(), anyInt())).thenReturn(List.of(row(plain, "uploads/plain", null), row(shared, "uploads/shared", assetShared), row(UUID.randomUUID(), "media/x/y", asset)));
        when(store.countOtherLiveReferences(eq("uploads/shared"), eq(shared))).thenReturn(1);
        assertThat(sweeper.purgeDue()).isEqualTo(2);
        verify(storage).delete("uploads/plain");
        verify(mediaEvents).publishDeleteAsset(asset);
        verify(mediaEvents, never()).publishDeleteAsset(assetShared);             // kept: still referenced
        verify(store).clearStorage(shared);
    }

    @Test void expiredDisappearingMessagesScheduleTheirFilesForRemoval() {
        ChatAttachmentSweeper sweeper = new ChatAttachmentSweeper(store, props, processor, storage, mediaEvents);
        UUID a = UUID.randomUUID();
        when(store.findExpired(any(), anyInt())).thenReturn(List.of(row(a, "k", null)));
        when(store.markDeleted(eq(a), any())).thenReturn(true);
        assertThat(sweeper.expireDue()).isEqualTo(1);
    }

    @Test void abandonedUploadsAreClosed() {
        ChatAttachmentSweeper sweeper = new ChatAttachmentSweeper(store, props, processor, storage, mediaEvents);
        UUID a = UUID.randomUUID();
        when(store.findAbandonedUploads(any(), anyInt())).thenReturn(List.of(row(a, null, null)));
        when(store.markDeleted(eq(a), any())).thenReturn(true);
        assertThat(sweeper.sweepAbandoned()).isEqualTo(1);
    }

    // ── lifecycle facade ────────────────────────────────────────────────────

    @Test void theLifecycleFacadeMapsEachEventToTheRightReasonAndNeverThrows() {
        LiveLocationService live = mock(LiveLocationService.class);
        ChatAttachmentService attachments = mock(ChatAttachmentService.class);
        ChatMediaLifecycle l = new ChatMediaLifecycle(live, attachments, props);
        UUID u = UUID.randomUUID(), v = UUID.randomUUID(), c = UUID.randomUUID();
        l.onSignedOut(u);                    verify(live).endAll(u, "SIGNED_OUT");
        l.onAccountDisabled(u);              verify(live).endAll(u, "REVOKED");
        l.onPermissionLost(u);               verify(live).endAll(u, "PERMISSION_LOST");
        l.onBlocked(u, v);                   verify(live).revokeBlocked(u, v);
        l.onLeftConversation(u, c);          verify(live).revokeInConversation(u, c);
        l.onConversationDeleted(c);          verify(live).revokeConversation(c);
        l.onAccountDeleted(u);               verify(attachments).deleteAllForUser(u);
        doThrow(new RuntimeException("redis down")).when(live).endAll(any(), eq("SIGNED_OUT"));
        l.onSignedOut(v);                    // sign-out must still succeed
    }

    @Test void withEveryFlagOffTheLifecycleDoesNothing() {
        LiveLocationService live = mock(LiveLocationService.class);
        props.getFlags().setLiveLocation(false);
        props.getFlags().setAttachments(false);
        new ChatMediaLifecycle(live, mock(ChatAttachmentService.class), props).onSignedOut(UUID.randomUUID());
        verifyNoInteractions(live);
    }

    // ── configuration ───────────────────────────────────────────────────────

    @Test void theDefaultsAreTheSpecsAndValid() {
        ChatMediaProperties p = new ChatMediaProperties();
        p.validate();
        assertThat(p.getLimits().getVoiceMaxSeconds()).isEqualTo(900);
        assertThat(p.getLimits().getPhotosPerSend()).isEqualTo(10);
        assertThat(p.getLimits().getPhotoMaxBytes()).isEqualTo(25L * 1024 * 1024);
        assertThat(p.getLimits().getVideoMaxBytes()).isEqualTo(31_457_280L);
        assertThat(p.getLimits().getFileMaxBytes()).isEqualTo(50L * 1024 * 1024);
        assertThat(p.getLimits().getAttachmentsPerMessage()).isEqualTo(10);
        assertThat(p.getLimits().getCaptionMaxChars()).isEqualTo(1024);
        assertThat(p.getAttachments().getUrlTtlSeconds()).isEqualTo(600);
        assertThat(p.getLocation().getLiveDurationsSeconds()).containsExactly(900, 3600, 28800);
        assertThat(p.getLocation().getDefaultLiveDurationSeconds()).isEqualTo(3600);
        assertThat(p.getLocation().getMinUpdateIntervalSeconds()).isEqualTo(10);
        assertThat(p.getLocation().getGroupMaxMembers()).isEqualTo(50);
        assertThat(p.getLocation().isKeepFinalPoint()).isFalse();
        assertThat(p.getVoice().getWaveformBuckets()).isEqualTo(64);
        assertThat(p.getVoice().getTargetBitrateKbps()).isEqualTo(48);
    }

    @Test void inconsistentConfigurationFailsStartup() {
        ChatMediaProperties p = new ChatMediaProperties();
        p.getLocation().setDefaultLiveDurationSeconds(1234);
        assertThatThrownBy(p::validate).isInstanceOf(IllegalStateException.class);
        p = new ChatMediaProperties();
        p.getAttachments().setLegacyRefs("MAYBE");
        assertThatThrownBy(p::validate).isInstanceOf(IllegalStateException.class);
        p = new ChatMediaProperties();
        p.getAttachments().setUrlMode("FTP");
        assertThatThrownBy(p::validate).isInstanceOf(IllegalStateException.class);
        p = new ChatMediaProperties();
        p.getLimits().setVoiceMaxSeconds(1);
        assertThatThrownBy(p::validate).isInstanceOf(IllegalStateException.class);
        p = new ChatMediaProperties();
        p.getVoice().setWaveformBuckets(2);
        assertThatThrownBy(p::validate).isInstanceOf(IllegalStateException.class);
        p = new ChatMediaProperties();
        p.getLocation().setMockPolicy("SHRUG");
        assertThatThrownBy(p::validate).isInstanceOf(IllegalStateException.class);
    }

    @Test void kindsMapToTheExistingMessageTypesAndSurfaces() {
        assertThat(AttachmentKind.parse(" voice ")).isEqualTo(AttachmentKind.VOICE);
        assertThat(AttachmentKind.parse("nope")).isNull();
        assertThat(AttachmentKind.AUDIO_FILE.messageType().name()).isEqualTo("AUDIO");
        assertThat(AttachmentKind.IMAGE.needsMalwareScan()).isFalse();
        assertThat(AttachmentKind.FILE.needsMalwareScan()).isTrue();
        assertThat(AttachmentKind.FILE.downloadOnly()).isTrue();
        assertThat(AttachmentKind.VOICE.downloadOnly()).isFalse();
    }

    @Test void theStateMachineOnlyAllowsTheDocumentedMoves() {
        assertThat(AttachmentState.READY.visibleToReceivers()).isTrue();
        for (AttachmentState s : AttachmentState.values()) if (s != AttachmentState.READY) assertThat(s.visibleToReceivers()).as(s.name()).isFalse();
        assertThat(AttachmentState.UPLOADING.canMoveTo(AttachmentState.READY)).isFalse();      // no skipping the scan
        assertThat(AttachmentState.PROCESSING.canMoveTo(AttachmentState.READY)).isTrue();
        assertThat(AttachmentState.BLOCKED.canMoveTo(AttachmentState.READY)).isFalse();
        assertThat(AttachmentState.DELETED.next()).isEmpty();
        assertThat(AttachmentState.FAILED.canMoveTo(AttachmentState.PROCESSING)).isTrue();     // Retry
    }

    // ── the media proxy's download rule ─────────────────────────────────────

    @Test void markupCapableTypesAreForcedToDownloadAndPlainMediaIsNot() throws Exception {
        Method m = ak.dev.nibras.app.common.controller.MediaController.class.getDeclaredMethod("forcesDownload", String.class);
        m.setAccessible(true);
        for (String t : new String[] {"text/html", "text/html; charset=utf-8", "TEXT/HTML", "image/svg+xml", "application/xhtml+xml", "application/xml", "text/xml", "text/javascript", "application/javascript"}) {
            assertThat((boolean) m.invoke(null, t)).as(t).isTrue();
        }
        for (String t : new String[] {"image/png", "image/jpeg", "video/mp4", "audio/mp4", "application/pdf", "text/plain", "application/octet-stream", null}) {
            assertThat((boolean) m.invoke(null, t)).as(String.valueOf(t)).isFalse();
        }
    }
}
