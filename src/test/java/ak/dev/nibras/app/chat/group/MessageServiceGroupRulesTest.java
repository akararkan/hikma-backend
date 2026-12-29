package ak.dev.nibras.app.chat.group;

import ak.dev.nibras.app.chat.cassandra.entity.MessageByIdEntity;
import ak.dev.nibras.app.chat.cassandra.repository.MessageByConversationRepository;
import ak.dev.nibras.app.chat.cassandra.repository.MessageByIdRepository;
import ak.dev.nibras.app.chat.dto.GroupSettings;
import ak.dev.nibras.app.chat.entity.Conversation;
import ak.dev.nibras.app.chat.entity.ConversationMember;
import ak.dev.nibras.app.chat.entity.ConversationPin;
import ak.dev.nibras.app.chat.enums.ConversationType;
import ak.dev.nibras.app.chat.enums.MemberRole;
import ak.dev.nibras.app.chat.enums.MemberScope;
import ak.dev.nibras.app.chat.enums.MemberStatus;
import ak.dev.nibras.app.chat.enums.SystemEventType;
import ak.dev.nibras.app.chat.repository.ConversationMemberRepository;
import ak.dev.nibras.app.chat.repository.ConversationPinRepository;
import ak.dev.nibras.app.chat.repository.ConversationRepository;
import ak.dev.nibras.app.chat.service.MessageService;
import ak.dev.nibras.app.chat.service.SystemMessageService;
import ak.dev.nibras.app.common.exception.BadRequestException;
import ak.dev.nibras.app.common.exception.ForbiddenException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.lang.reflect.Constructor;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The group rules where they bite in {@link MessageService}: the edit window, the delete-for-everyone window, the
 * "Removed by an admin" marker, and the pin limit / expiry. MessageService has ~35 collaborators, so it is built
 * reflectively with a mock for each — only the ones a rule touches are stubbed.
 */
class MessageServiceGroupRulesTest {

    final Map<Class<?>, Object> mocks = new HashMap<>();
    GroupProperties props = new GroupProperties();
    MessageService svc;

    final UUID cid = UUID.randomUUID(), sender = UUID.randomUUID(), admin = UUID.randomUUID(), plain = UUID.randomUUID();
    Conversation group;
    long messageId = 4242L;

    @SuppressWarnings("unchecked") <T> T m(Class<T> type) { return (T) mocks.get(type); }

    @BeforeEach
    void setUp() throws Exception {
        Constructor<?> c = MessageService.class.getDeclaredConstructors()[0];
        Object[] args = new Object[c.getParameterCount()];
        Class<?>[] types = c.getParameterTypes();
        for (int i = 0; i < types.length; i++) {
            Object arg = types[i] == GroupProperties.class ? props : mock(types[i]);
            mocks.put(types[i], arg);
            args[i] = arg;
        }
        c.setAccessible(true);
        svc = (MessageService) c.newInstance(args);

        group = Conversation.builder().id(cid).type(ConversationType.GROUP).title("g").ownerId(sender)
                .groupSettings(GroupSettings.defaults()).memberCount(5).build();
        when(m(ConversationRepository.class).findById(cid)).thenReturn(Optional.of(group));
        when(m(ConversationMemberRepository.class).findMember(cid, sender)).thenReturn(Optional.of(member(sender, MemberRole.MEMBER)));
        when(m(ConversationMemberRepository.class).findMember(cid, admin)).thenReturn(Optional.of(member(admin, MemberRole.ADMIN)));
        when(m(ConversationMemberRepository.class).findMember(cid, plain)).thenReturn(Optional.of(member(plain, MemberRole.MEMBER)));
    }

    ConversationMember member(UUID id, MemberRole role) {
        ConversationMember cm = ConversationMember.of(group == null ? Conversation.builder().id(cid).build() : group, id, role);
        cm.setStatus(MemberStatus.ACTIVE);
        cm.setJoinedAt(LocalDateTime.now().minusDays(30));
        return cm;
    }

    MessageByIdEntity message(Instant createdAt) {
        MessageByIdEntity e = MessageByIdEntity.builder().messageId(messageId).conversationId(cid).bucket(1).senderId(sender)
                .type("TEXT").body("hello").deleted(false).createdAt(createdAt).build();
        when(m(MessageByIdRepository.class).findById(messageId)).thenReturn(Optional.of(e));
        return e;
    }

    // ───────────────────────────── edit window ─────────────────────────────

    @Test
    void editingAfterTheWindowIsRefusedWithAStableCode() {
        message(Instant.now().minusSeconds(16 * 60));
        assertThatThrownBy(() -> svc.edit(messageId, sender, "changed"))
                .isInstanceOfSatisfying(ForbiddenException.class, e -> assertThat(e.getErrorCode()).isEqualTo("EDIT_WINDOW_EXPIRED"));
        verify(m(MessageByIdRepository.class), never()).editBody(anyLong(), anyString(), any());
    }

    @Test
    void theEditWindowIsConfigurableAndZeroMeansUnlimited() {
        message(Instant.now().minusSeconds(10 * 24 * 3600));
        props.setEditWindowMinutes(0);
        // Unlimited: the window check passes and the call proceeds to the next stage (moderation, which is a bare mock here).
        assertThatCode(() -> { try { svc.edit(messageId, sender, "changed"); } catch (NullPointerException expectedFromBareMock) { } })
                .doesNotThrowAnyException();
    }

    @Test
    void onlyTheSenderEditsEvenWithinTheWindow() {
        message(Instant.now());
        assertThatThrownBy(() -> svc.edit(messageId, plain, "hijack")).isInstanceOf(ForbiddenException.class);
    }

    // ───────────────────────────── delete ─────────────────────────────

    @Test
    void theSenderCanDeleteForEveryoneWithin48Hours() {
        message(Instant.now().minusSeconds(47 * 3600));
        svc.delete(messageId, sender);
        verify(m(MessageByConversationRepository.class)).tombstone(eq(cid), eq(1), eq(messageId));
        verify(m(MessageByIdRepository.class)).tombstone(messageId);
        verify(m(MessageByIdRepository.class), never()).tombstoneRemovedByAdmin(anyLong());
        verify(m(GroupStore.class), never()).audit(any(), any(), eq("MESSAGE_REMOVED_BY_ADMIN"), any(), anyString());
    }

    @Test
    void deleteForEveryoneReplacesTheStoredInboxPreview() {
        message(Instant.now());
        svc.delete(messageId, sender);
        // guarded in SQL by last_message_id = :messageId, so an older message leaves the preview alone
        verify(m(ConversationRepository.class)).markLastMessageDeleted(cid, messageId, "Message deleted");
    }

    @Test
    void deleteForMeLeavesTheInboxPreviewAlone() {
        message(Instant.now());
        svc.deleteForMe(messageId, sender);
        verify(m(ConversationRepository.class), never()).refreshLastMessagePreview(any(), anyLong(), any());
        // the per-viewer "deleted for me" state is read from hidden_messages at list time, never written to the row
        verify(m(ConversationRepository.class), never()).markLastMessageDeleted(any(), anyLong(), any());
    }

    @Test
    void anEditRewritesTheStoredInboxPreview() {
        MessageByIdEntity e = message(Instant.now());
        e.setDelivered(true);
        when(m(ak.dev.nibras.app.moderation.service.ContentModerationService.class).submitOrThrow(any()))
                .thenReturn(ak.dev.nibras.app.moderation.service.ModerationOutcome.passthrough("DISABLED"));
        svc.edit(messageId, sender, "changed");
        verify(m(ConversationRepository.class)).refreshLastMessagePreview(cid, messageId, "changed");
    }

    @Test
    void afterThe48HoursTheSenderCanNoLongerDeleteForEveryone() {
        message(Instant.now().minusSeconds(49 * 3600));
        assertThatThrownBy(() -> svc.delete(messageId, sender))
                .isInstanceOfSatisfying(ForbiddenException.class, e -> assertThat(e.getErrorCode()).isEqualTo("DELETE_WINDOW_EXPIRED"));
        verify(m(MessageByIdRepository.class), never()).tombstone(anyLong());
    }

    @Test
    void anAdminCanDeleteAnyMessageAtAnyAgeAndTheTombstoneSaysSo() {
        message(Instant.now().minusSeconds(400L * 24 * 3600));          // over a year old: admins are never time-bound
        svc.delete(messageId, admin);
        verify(m(MessageByConversationRepository.class)).tombstoneRemovedByAdmin(eq(cid), eq(1), eq(messageId));
        verify(m(MessageByIdRepository.class)).tombstoneRemovedByAdmin(messageId);
        verify(m(MessageByIdRepository.class), never()).tombstone(anyLong());
        // the audit row names who and whose, never the content
        ArgumentCaptor<String> details = ArgumentCaptor.forClass(String.class);
        verify(m(GroupStore.class)).audit(eq(cid), eq(admin), eq("MESSAGE_REMOVED_BY_ADMIN"), eq(sender), details.capture());
        assertThat(details.getValue()).doesNotContain("hello");
        verify(m(ExpiringFilesService.class)).forget(messageId);
    }

    @Test
    void aPlainMemberCannotDeleteSomeoneElsesMessage() {
        message(Instant.now());
        assertThatThrownBy(() -> svc.delete(messageId, plain)).isInstanceOf(ForbiddenException.class);
        verify(m(MessageByIdRepository.class), never()).tombstone(anyLong());
        verify(m(MessageByIdRepository.class), never()).tombstoneRemovedByAdmin(anyLong());
    }

    @Test
    void deletingTwiceIsIdempotent() {
        MessageByIdEntity e = message(Instant.now());
        e.setDeleted(true);
        svc.delete(messageId, sender);
        verify(m(MessageByIdRepository.class), never()).tombstone(anyLong());
    }

    @Test
    void windowsApplyAcrossTheFlag() {
        props.setDeleteForEveryoneHours(0);                               // unlimited
        message(Instant.now().minusSeconds(400L * 24 * 3600));
        svc.delete(messageId, sender);
        verify(m(MessageByIdRepository.class)).tombstone(messageId);
    }

    // ───────────────────────────── pins ─────────────────────────────

    void pinnable() {
        message(Instant.now());
        when(m(ConversationPinRepository.class).findByConversationIdAndMessageId(cid, messageId)).thenReturn(Optional.empty());
    }

    @Test
    void aFourthPinIsRefusedInAGroup() {
        pinnable();
        when(m(GroupStore.class).pinCount(cid)).thenReturn(3);
        assertThatThrownBy(() -> svc.pinMessage(cid, messageId, admin))
                .isInstanceOfSatisfying(BadRequestException.class, e -> assertThat(e.getErrorCode()).isEqualTo("PIN_LIMIT"));
        verify(m(ConversationPinRepository.class), never()).save(any());
    }

    @Test
    void aPinCanExpireAndTheTimelineSaysSo() {
        pinnable();
        when(m(GroupStore.class).pinCount(cid)).thenReturn(1);
        svc.pinMessage(cid, messageId, admin, 24);
        ArgumentCaptor<ConversationPin> pin = ArgumentCaptor.forClass(ConversationPin.class);
        verify(m(ConversationPinRepository.class)).save(pin.capture());
        assertThat(pin.getValue().getExpiresAt()).isBetween(LocalDateTime.now().plusHours(23), LocalDateTime.now().plusHours(25));
        assertThat(pin.getValue().isLive()).isTrue();
        verify(m(SystemMessageService.class)).write(eq(cid), eq(SystemEventType.PINNED), eq(admin), anyString(), anyString(), any(), any());
        verify(m(GroupStore.class)).audit(eq(cid), eq(admin), eq("MESSAGE_PINNED"), any(), anyString());
    }

    @Test
    void anExpiredPinIsNotLive() {
        ConversationPin p = ConversationPin.builder().expiresAt(LocalDateTime.now().minusSeconds(1)).build();
        assertThat(p.isLive()).isFalse();
        assertThat(ConversationPin.builder().build().isLive()).as("no expiry = until unpinned").isTrue();
    }

    @Test
    void onlyThePresetPinDurationsAreAccepted() {
        pinnable();
        for (int hours : new int[]{24, 168, 720, 0}) {
            when(m(GroupStore.class).pinCount(cid)).thenReturn(0);
            assertThatCode(() -> svc.pinMessage(cid, messageId, admin, hours)).as("hours=" + hours).doesNotThrowAnyException();
        }
        assertThatThrownBy(() -> svc.pinMessage(cid, messageId, admin, 5)).isInstanceOf(BadRequestException.class);
    }

    @Test
    void membersCannotPinWhenTheGroupSaysAdminsOnly() {
        group.setGroupSettings(GroupSettings.builder().whoCanPin(MemberScope.ADMINS_ONLY).build());
        pinnable();
        assertThatThrownBy(() -> svc.pinMessage(cid, messageId, plain)).isInstanceOf(ForbiddenException.class);
    }

    @Test
    void theLimitDoesNotApplyToDirectChats() {
        Conversation dm = Conversation.builder().id(cid).type(ConversationType.DIRECT).build();
        when(m(ConversationRepository.class).findById(cid)).thenReturn(Optional.of(dm));
        pinnable();
        when(m(GroupStore.class).pinCount(cid)).thenReturn(99);
        assertThatCode(() -> svc.pinMessage(cid, messageId, sender)).doesNotThrowAnyException();
    }

    private static long anyLong() { return org.mockito.ArgumentMatchers.anyLong(); }
}
