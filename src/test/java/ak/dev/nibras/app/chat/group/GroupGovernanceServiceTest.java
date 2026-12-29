package ak.dev.nibras.app.chat.group;

import ak.dev.nibras.app.chat.cassandra.entity.MessageByConversationEntity;
import ak.dev.nibras.app.chat.cassandra.repository.MessageByConversationRepository;
import ak.dev.nibras.app.chat.dto.GroupSettings;
import ak.dev.nibras.app.chat.dto.response.JoinByTokenResponse;
import ak.dev.nibras.app.chat.dto.response.MemberResponse;
import ak.dev.nibras.app.chat.entity.Conversation;
import ak.dev.nibras.app.chat.entity.ConversationInvite;
import ak.dev.nibras.app.chat.entity.ConversationMember;
import ak.dev.nibras.app.chat.enums.ConversationType;
import ak.dev.nibras.app.chat.enums.MemberRole;
import ak.dev.nibras.app.chat.enums.MemberScope;
import ak.dev.nibras.app.chat.enums.MemberStatus;
import ak.dev.nibras.app.chat.enums.SystemEventType;
import ak.dev.nibras.app.chat.mapper.ChatMapper;
import ak.dev.nibras.app.chat.permission.ChatRelationshipService;
import ak.dev.nibras.app.chat.realtime.ChatRealtimeBroadcaster;
import ak.dev.nibras.app.chat.repository.ConversationInviteRepository;
import ak.dev.nibras.app.chat.repository.ConversationMemberRepository;
import ak.dev.nibras.app.chat.repository.ConversationRepository;
import ak.dev.nibras.app.chat.service.ChatNotificationService;
import ak.dev.nibras.app.chat.service.ConversationService;
import ak.dev.nibras.app.chat.service.SystemMessageService;
import ak.dev.nibras.app.chat.util.SnowflakeIdGenerator;
import ak.dev.nibras.app.common.exception.BadRequestException;
import ak.dev.nibras.app.common.exception.ForbiddenException;
import ak.dev.nibras.app.user.entity.User;
import ak.dev.nibras.app.user.repository.UserRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

import java.security.MessageDigest;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** The governance flows with the collaborators mocked: who is added, invited, refused, promoted, or asked to wait. */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class GroupGovernanceServiceTest {

    @Mock GroupStore store;
    @Mock ConversationRepository conversationRepo;
    @Mock ConversationMemberRepository memberRepo;
    @Mock ConversationInviteRepository inviteRepo;
    @Mock MessageByConversationRepository messageRepo;
    @Mock SystemMessageService systemMessages;
    @Mock ChatNotificationService notifications;
    @Mock ChatRealtimeBroadcaster broadcaster;
    @Mock ChatRelationshipService relationships;
    @Mock UserRepository userRepository;
    @Mock ConversationService conversationService;
    @Mock ChatMapper mapper;

    GroupProperties props = new GroupProperties();
    GroupGovernanceService svc;

    final UUID cid = UUID.randomUUID(), owner = UUID.randomUUID();
    Conversation group;

    @BeforeEach
    void setUp() {
        svc = new GroupGovernanceService(props, store, conversationRepo, memberRepo, inviteRepo, messageRepo, systemMessages,
                notifications, broadcaster, relationships, userRepository, conversationService, mapper, new ObjectMapper());
        group = Conversation.builder().id(cid).type(ConversationType.GROUP).title("Reading circle").ownerId(owner)
                .groupSettings(GroupSettings.defaults()).memberCount(10).build();
        when(conversationRepo.findById(cid)).thenReturn(Optional.of(group));
        when(memberRepo.findMember(cid, owner)).thenReturn(Optional.of(member(owner, MemberRole.OWNER, MemberStatus.ACTIVE, 100)));
        when(memberRepo.findActiveMemberIds(cid)).thenReturn(List.of(owner));
        when(store.readableMemberCount(cid)).thenReturn(10);
        when(relationships.blockedEitherWayIds(any())).thenReturn(Set.of());
        when(store.bannedAmong(any(), anyCollection())).thenReturn(List.of());
        when(store.whoCanAddMe(any())).thenReturn("EVERYONE");
        when(store.hasPendingInvitation(any(), any())).thenReturn(false);
        when(userRepository.findActiveByIdIn(anyCollection())).thenAnswer(inv -> ((java.util.Collection<UUID>) inv.getArgument(0)).stream().map(this::user).toList());
        when(userRepository.findById(any())).thenAnswer(inv -> Optional.of(user(inv.getArgument(0))));
    }

    User user(UUID id) { return User.builder().id(id).username("u" + id.toString().substring(0, 4)).fname("F").lname("L").build(); }

    ConversationMember member(UUID id, MemberRole role, MemberStatus status, int daysAgo) {
        ConversationMember m = ConversationMember.of(group == null ? Conversation.builder().id(cid).build() : group, id, role);
        m.setStatus(status);
        m.setJoinedAt(LocalDateTime.now().minusDays(daysAgo));
        return m;
    }

    // ────────────────────────── adding members ──────────────────────────

    @Test
    void addMembersSplitsPeopleByTheirOwnSetting() {
        UUID everyone = UUID.randomUUID(), friendsOnly = UUID.randomUUID(), blocked = UUID.randomUUID(), banned = UUID.randomUUID();
        when(store.whoCanAddMe(friendsOnly)).thenReturn("FRIENDS");
        when(relationships.isConnected(owner, friendsOnly)).thenReturn(false);
        when(relationships.blockedEitherWayIds(owner)).thenReturn(Set.of(blocked));
        when(store.bannedAmong(any(), anyCollection())).thenReturn(List.of(banned));
        when(store.openInvitation(any(), any(), any(), anyString(), any())).thenReturn(true);

        var result = svc.addMembers(cid, owner, List.of(everyone, friendsOnly, blocked, banned));

        assertThat(result.added()).containsExactly(everyone);
        assertThat(result.invited()).containsExactly(friendsOnly);
        assertThat(result.notAdded()).isEqualTo(2);                       // a COUNT: never says who was blocked or banned
        assertThat(result.groupFull()).isFalse();
        ArgumentCaptor<ConversationMember> inserted = ArgumentCaptor.forClass(ConversationMember.class);
        verify(memberRepo).insert(inserted.capture());
        assertThat(inserted.getValue().getId().getUserId()).isEqualTo(everyone);
        assertThat(inserted.getValue().getJoinSource()).isEqualTo("ADDED_BY_ADMIN");
        verify(conversationRepo).adjustMemberCount(cid, 1);
        verify(store).openInvitation(eq(cid), eq(friendsOnly), eq(owner), eq("INVITE"), any(LocalDateTime.class));
        verify(notifications).notifyGroupInvitation(eq(friendsOnly), eq(owner), eq(cid), anyString(), anyString(), eq(false));
        verify(notifications).notifyAddedToGroup(eq(everyone), eq(owner), eq(cid), anyString(), anyString());
        verify(notifications, never()).notifyAddedToGroup(eq(blocked), any(), any(), any(), any());
    }

    @Test
    void someoneWhoLeftIsAskedToConfirmNotPulledBack() {
        UUID leaver = UUID.randomUUID();
        when(memberRepo.findMembersIn(eq(cid), anyCollection())).thenReturn(List.of(member(leaver, MemberRole.MEMBER, MemberStatus.LEFT, 5)));
        when(store.openInvitation(any(), any(), any(), anyString(), any())).thenReturn(true);

        var result = svc.addMembers(cid, owner, List.of(leaver));

        assertThat(result.added()).isEmpty();
        assertThat(result.confirmationSent()).containsExactly(leaver);
        verify(memberRepo, never()).insert(any());
        verify(memberRepo, never()).update(any());
        verify(store).openInvitation(eq(cid), eq(leaver), eq(owner), eq("REJOIN"), any());
        verify(notifications).notifyGroupInvitation(eq(leaver), eq(owner), eq(cid), anyString(), anyString(), eq(true));
    }

    @Test
    void groupAtItsLimitAddsNobodyAndSaysSo() {
        when(store.readableMemberCount(cid)).thenReturn(props.getMaxMembers());
        var result = svc.addMembers(cid, owner, List.of(UUID.randomUUID(), UUID.randomUUID()));
        assertThat(result.groupFull()).isTrue();
        assertThat(result.added()).isEmpty();
        verify(memberRepo, never()).insert(any());
    }

    @Test
    void theLimitIsRespectedMidBatch() {
        when(store.readableMemberCount(cid)).thenReturn(props.getMaxMembers() - 2);   // room for exactly two
        var result = svc.addMembers(cid, owner, List.of(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID()));
        assertThat(result.added()).hasSize(2);
        assertThat(result.groupFull()).isTrue();
    }

    @Test
    void aPlainMemberCannotAddWhenTheGroupSaysAdminsOnly() {
        UUID plain = UUID.randomUUID();
        group.setGroupSettings(GroupSettings.builder().whoCanAddMembers(MemberScope.ADMINS_ONLY).build());
        when(memberRepo.findMember(cid, plain)).thenReturn(Optional.of(member(plain, MemberRole.MEMBER, MemberStatus.ACTIVE, 3)));
        assertThatThrownBy(() -> svc.addMembers(cid, plain, List.of(UUID.randomUUID())))
                .isInstanceOf(ForbiddenException.class);
        verify(memberRepo, never()).insert(any());
    }

    @Test
    void theHistoryRuleIsStampedOnNewcomers() {
        GroupSettings s = GroupSettings.defaults();
        s.setHistoryMode(HistoryMode.OFF);
        group.setGroupSettings(s);
        group.setLastMessageId(5_000L);
        UUID newcomer = UUID.randomUUID();
        svc.addMembers(cid, owner, List.of(newcomer));
        ArgumentCaptor<ConversationMember> inserted = ArgumentCaptor.forClass(ConversationMember.class);
        verify(memberRepo).insert(inserted.capture());
        assertThat(inserted.getValue().getHistoryFromMessageId()).isEqualTo(5_001L);   // only messages after the join
    }

    @Test
    @SuppressWarnings("unchecked")
    void lastFiftyHistoryFindsThe50thNewestMessage() {
        GroupSettings s = GroupSettings.defaults();
        s.setHistoryMode(HistoryMode.LAST_50);
        group.setGroupSettings(s);
        long last = ((System.currentTimeMillis() - SnowflakeIdGenerator.CUSTOM_EPOCH) << 22) | 7;
        group.setLastMessageId(last);
        when(messageRepo.firstPage(eq(cid), anyInt(), anyInt())).thenAnswer(inv -> {
            int limit = inv.getArgument(2);
            List<MessageByConversationEntity> rows = new ArrayList<>();
            for (int i = 0; i < limit; i++) rows.add(MessageByConversationEntity.builder().messageId(last - i).build());
            return rows;
        });
        assertThat(svc.historyFloorFor(group)).isEqualTo(last - 49);
    }

    // ────────────────────────── leaving and succession ──────────────────────────

    @Test
    void ownerLeavingHandsOverToTheLongestServingAdmin() {
        UUID adminOld = UUID.randomUUID(), adminNew = UUID.randomUUID(), plain = UUID.randomUUID();
        LocalDateTime now = LocalDateTime.now();
        when(store.memberBriefs(cid)).thenReturn(List.of(
                new GroupStore.MemberBrief(owner, "OWNER", "ACTIVE", now.minusDays(200)),
                new GroupStore.MemberBrief(adminNew, "ADMIN", "ACTIVE", now.minusDays(10)),
                new GroupStore.MemberBrief(adminOld, "ADMIN", "ACTIVE", now.minusDays(90)),
                new GroupStore.MemberBrief(plain, "MEMBER", "ACTIVE", now.minusDays(150))));
        ConversationMember heir = member(adminOld, MemberRole.ADMIN, MemberStatus.ACTIVE, 90);
        when(memberRepo.findMember(cid, adminOld)).thenReturn(Optional.of(heir));

        var result = svc.leave(cid, owner, false, null);

        assertThat(result.groupDeleted()).isFalse();
        assertThat(result.newOwnerId()).isEqualTo(adminOld);
        assertThat(heir.getRole()).isEqualTo(MemberRole.OWNER);
        verify(conversationRepo, never()).softDelete(any(), any());
        verify(systemMessages).write(eq(cid), eq(SystemEventType.OWNERSHIP_TRANSFERRED), eq(owner), anyString(), anyString(), any(), any());
        verify(systemMessages).write(eq(cid), eq(SystemEventType.MEMBER_LEFT), eq(owner), anyString(), anyString(), any(), any());
    }

    @Test
    void ownerCanNameTheirSuccessor() {
        UUID chosen = UUID.randomUUID(), other = UUID.randomUUID();
        LocalDateTime now = LocalDateTime.now();
        when(store.memberBriefs(cid)).thenReturn(List.of(
                new GroupStore.MemberBrief(owner, "OWNER", "ACTIVE", now.minusDays(200)),
                new GroupStore.MemberBrief(other, "ADMIN", "ACTIVE", now.minusDays(100)),
                new GroupStore.MemberBrief(chosen, "MEMBER", "ACTIVE", now.minusDays(1))));
        ConversationMember heir = member(chosen, MemberRole.MEMBER, MemberStatus.ACTIVE, 1);
        when(memberRepo.findMember(cid, chosen)).thenReturn(Optional.of(heir));
        assertThat(svc.leave(cid, owner, false, chosen).newOwnerId()).isEqualTo(chosen);
        assertThat(heir.getRole()).isEqualTo(MemberRole.OWNER);
    }

    @Test
    void namingSomeoneWhoIsNotActiveAsSuccessorIsRefused() {
        UUID ghost = UUID.randomUUID();
        when(store.memberBriefs(cid)).thenReturn(List.of(
                new GroupStore.MemberBrief(owner, "OWNER", "ACTIVE", LocalDateTime.now().minusDays(9)),
                new GroupStore.MemberBrief(ghost, "MEMBER", "LEFT", LocalDateTime.now().minusDays(8))));
        assertThatThrownBy(() -> svc.leave(cid, owner, false, ghost)).isInstanceOf(BadRequestException.class);
    }

    @Test
    void ownerLeavingAnEmptyGroupDeletesIt() {
        when(store.memberBriefs(cid)).thenReturn(List.of(new GroupStore.MemberBrief(owner, "OWNER", "ACTIVE", LocalDateTime.now().minusDays(9))));
        var result = svc.leave(cid, owner, false, null);
        assertThat(result.groupDeleted()).isTrue();
        verify(conversationRepo).softDelete(eq(cid), any(LocalDateTime.class));
    }

    @Test
    void aQuietLeaveIsNotAnnouncedInTheTimeline() {
        UUID plain = UUID.randomUUID();
        when(memberRepo.findMember(cid, plain)).thenReturn(Optional.of(member(plain, MemberRole.MEMBER, MemberStatus.ACTIVE, 4)));
        svc.leave(cid, plain, true, null);
        verify(store).markQuietLeft(cid, plain, true);
        verify(systemMessages, never()).write(any(), eq(SystemEventType.MEMBER_LEFT), any(), anyString(), anyString(), any(), any());
    }

    @Test
    void aPlainLeaveIsAnnouncedAndTheMemberIsMarkedLeft() {
        UUID plain = UUID.randomUUID();
        ConversationMember me = member(plain, MemberRole.MEMBER, MemberStatus.ACTIVE, 4);
        when(memberRepo.findMember(cid, plain)).thenReturn(Optional.of(me));
        svc.leave(cid, plain, false, null);
        assertThat(me.getStatus()).isEqualTo(MemberStatus.LEFT);
        verify(conversationRepo).adjustMemberCount(cid, -1);
        verify(systemMessages).write(eq(cid), eq(SystemEventType.MEMBER_LEFT), eq(plain), anyString(), anyString(), any(), any());
    }

    // ────────────────────────── removing and banning ──────────────────────────

    @Test
    void ownerCanBanAMemberAndTheBanIsRecorded() {
        UUID target = UUID.randomUUID();
        ConversationMember t = member(target, MemberRole.MEMBER, MemberStatus.ACTIVE, 4);
        when(memberRepo.findMember(cid, target)).thenReturn(Optional.of(t));
        svc.remove(cid, owner, target, true, "spam");
        assertThat(t.getStatus()).isEqualTo(MemberStatus.REMOVED);
        verify(store).ban(cid, target, owner, "spam");
        verify(store).decideRequest(cid, target, "DECLINED", owner);       // pending asks from them are void
        verify(systemMessages).write(eq(cid), eq(SystemEventType.MEMBER_BANNED), eq(owner), anyString(), anyString(), any(), any());
    }

    @Test
    void anAdminCannotBanAnotherAdminOrTheOwner() {
        UUID admin = UUID.randomUUID(), otherAdmin = UUID.randomUUID();
        when(memberRepo.findMember(cid, admin)).thenReturn(Optional.of(member(admin, MemberRole.ADMIN, MemberStatus.ACTIVE, 30)));
        when(memberRepo.findMember(cid, otherAdmin)).thenReturn(Optional.of(member(otherAdmin, MemberRole.ADMIN, MemberStatus.ACTIVE, 20)));
        assertThatThrownBy(() -> svc.remove(cid, admin, otherAdmin, true, null)).isInstanceOf(ForbiddenException.class);
        assertThatThrownBy(() -> svc.remove(cid, admin, owner, true, null)).isInstanceOf(ForbiddenException.class);
        verify(store, never()).ban(any(), any(), any(), any());
    }

    @Test
    void theOwnerCannotBeRemovedByAnyone() {
        assertThatThrownBy(() -> svc.remove(cid, owner, owner, false, null)).isInstanceOf(ForbiddenException.class);
    }

    @Test
    void aBannedPersonCanBePreBannedEvenIfNotAMember() {
        UUID stranger = UUID.randomUUID();
        when(memberRepo.findMember(cid, stranger)).thenReturn(Optional.empty());
        svc.remove(cid, owner, stranger, true, null);
        verify(store).ban(cid, stranger, owner, null);
    }

    // ────────────────────────── invite links and join requests ──────────────────────────

    ConversationInvite invite(UUID id) {
        return ConversationInvite.builder().id(id).conversationId(cid).tokenHash(sha("tok")).createdByUser(owner).build();
    }

    static String sha(String s) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(s.getBytes(java.nio.charset.StandardCharsets.UTF_8))); }
        catch (Exception e) { throw new IllegalStateException(e); }
    }

    @Test
    void aBannedPersonGetsTheSameNeutralAnswerAsADeadLink() {
        UUID visitor = UUID.randomUUID();
        when(inviteRepo.findByTokenHash(sha("tok"))).thenReturn(Optional.of(invite(UUID.randomUUID())));
        when(store.isBanned(cid, visitor)).thenReturn(true);
        assertThatThrownBy(() -> svc.join(visitor, "tok"))
                .isInstanceOf(ForbiddenException.class).hasMessageContaining("invalid or has expired");
        when(inviteRepo.findByTokenHash(sha("dead"))).thenReturn(Optional.empty());
        assertThatThrownBy(() -> svc.join(visitor, "dead"))
                .isInstanceOf(ForbiddenException.class).hasMessageContaining("invalid or has expired");
    }

    @Test
    void joiningByLinkAddsTheMemberAndConsumesAUse() {
        UUID visitor = UUID.randomUUID(), inviteId = UUID.randomUUID();
        when(inviteRepo.findByTokenHash(sha("tok"))).thenReturn(Optional.of(invite(inviteId)));
        when(inviteRepo.consumeUse(inviteId)).thenReturn(1);
        when(memberRepo.findMember(cid, visitor)).thenReturn(Optional.empty());
        when(conversationService.get(cid, visitor)).thenReturn(null);

        JoinByTokenResponse r = svc.join(visitor, "tok");

        assertThat(r.status()).isEqualTo("JOINED");
        verify(inviteRepo).consumeUse(inviteId);
        verify(memberRepo).insert(any(ConversationMember.class));
        verify(conversationRepo).adjustMemberCount(cid, 1);
        verify(systemMessages).write(eq(cid), eq(SystemEventType.MEMBER_JOINED), eq(visitor), anyString(), anyString(), any(), any());
    }

    @Test
    void approvalGroupsTurnTheLinkIntoARequest() {
        UUID visitor = UUID.randomUUID(), inviteId = UUID.randomUUID();
        GroupSettings s = GroupSettings.defaults();
        s.setRequireJoinApproval(true);
        group.setGroupSettings(s);
        when(inviteRepo.findByTokenHash(sha("tok"))).thenReturn(Optional.of(invite(inviteId)));
        when(memberRepo.findMember(cid, visitor)).thenReturn(Optional.empty());
        when(store.openJoinRequest(cid, visitor, inviteId)).thenReturn(true);

        JoinByTokenResponse r = svc.join(visitor, "tok");

        assertThat(r.status()).isEqualTo("REQUESTED");
        assertThat(r.conversation()).isNull();
        verify(inviteRepo, never()).consumeUse(any());          // nothing is used up until an admin says yes
        verify(memberRepo, never()).insert(any());
        verify(notifications).notifyJoinRequest(eq(owner), eq(visitor), eq(cid), anyString(), anyString());
    }

    @Test
    void anApprovalOnlyLinkAlsoRequestsEvenInAnOpenGroup() {
        UUID visitor = UUID.randomUUID(), inviteId = UUID.randomUUID();
        when(inviteRepo.findByTokenHash(sha("tok"))).thenReturn(Optional.of(invite(inviteId)));
        when(store.inviteRequiresApproval(inviteId)).thenReturn(true);
        when(memberRepo.findMember(cid, visitor)).thenReturn(Optional.empty());
        assertThat(svc.join(visitor, "tok").status()).isEqualTo("REQUESTED");
    }

    @Test
    void aSecondRequestDoesNotNotifyTheAdminsAgain() {
        UUID visitor = UUID.randomUUID(), inviteId = UUID.randomUUID();
        GroupSettings s = GroupSettings.defaults();
        s.setRequireJoinApproval(true);
        group.setGroupSettings(s);
        when(inviteRepo.findByTokenHash(sha("tok"))).thenReturn(Optional.of(invite(inviteId)));
        when(store.openJoinRequest(cid, visitor, inviteId)).thenReturn(false);       // already pending
        svc.join(visitor, "tok");
        verify(notifications, never()).notifyJoinRequest(any(), any(), any(), any(), any());
    }

    @Test
    void aFullGroupRefusesTheLinkWithAClearCode() {
        UUID visitor = UUID.randomUUID();
        when(inviteRepo.findByTokenHash(sha("tok"))).thenReturn(Optional.of(invite(UUID.randomUUID())));
        when(store.readableMemberCount(cid)).thenReturn(props.getMaxMembers());
        assertThatThrownBy(() -> svc.join(visitor, "tok"))
                .isInstanceOf(ForbiddenException.class).hasMessageContaining("full");
        verify(inviteRepo, never()).consumeUse(any());
    }

    @Test
    void approvingARequestAddsThePersonOnce() {
        UUID visitor = UUID.randomUUID();
        when(store.decideRequest(cid, visitor, "APPROVED", owner)).thenReturn(true);
        when(memberRepo.findMember(cid, visitor)).thenReturn(Optional.empty());
        svc.approveRequest(cid, owner, visitor);
        verify(memberRepo).insert(any(ConversationMember.class));
        verify(notifications).notifyJoinDecision(visitor, owner, cid, "Reading circle", true);
    }

    @Test
    void approvingTwiceIsIdempotent() {
        UUID visitor = UUID.randomUUID();
        when(store.decideRequest(cid, visitor, "APPROVED", owner)).thenReturn(false);   // someone else already decided
        svc.approveRequest(cid, owner, visitor);
        verify(memberRepo, never()).insert(any());
        verify(notifications, never()).notifyJoinDecision(any(), any(), any(), any(), anyBoolean());
    }

    @Test
    void approvingABannedPersonDeclinesInstead() {
        UUID visitor = UUID.randomUUID();
        when(store.isBanned(cid, visitor)).thenReturn(true);
        assertThatThrownBy(() -> svc.approveRequest(cid, owner, visitor)).isInstanceOf(BadRequestException.class);
        verify(store).decideRequest(cid, visitor, "DECLINED", owner);
        verify(memberRepo, never()).insert(any());
    }

    @Test
    void plainMembersCannotApprove() {
        UUID plain = UUID.randomUUID();
        when(memberRepo.findMember(cid, plain)).thenReturn(Optional.of(member(plain, MemberRole.MEMBER, MemberStatus.ACTIVE, 3)));
        assertThatThrownBy(() -> svc.approveRequest(cid, plain, UUID.randomUUID())).isInstanceOf(ForbiddenException.class);
        assertThatThrownBy(() -> svc.joinRequests(cid, plain)).isInstanceOf(ForbiddenException.class);
    }

    // ────────────────────────── invitations (the invitee's side) ──────────────────────────

    @Test
    void acceptingAnInvitationJoinsTheGroup() {
        UUID invitee = UUID.randomUUID();
        when(store.decideInvitation(cid, invitee, "ACCEPTED")).thenReturn(true);
        when(memberRepo.findMember(cid, invitee)).thenReturn(Optional.empty());
        svc.acceptInvitation(cid, invitee);
        verify(memberRepo).insert(any(ConversationMember.class));
        verify(conversationRepo).adjustMemberCount(cid, 1);
    }

    @Test
    void anExpiredOrDecidedInvitationCannotBeAccepted() {
        UUID invitee = UUID.randomUUID();
        when(store.decideInvitation(cid, invitee, "ACCEPTED")).thenReturn(false);
        assertThatThrownBy(() -> svc.acceptInvitation(cid, invitee)).isInstanceOf(ForbiddenException.class);
        verify(memberRepo, never()).insert(any());
    }

    @Test
    void aFullGroupLeavesTheInvitationPending() {
        UUID invitee = UUID.randomUUID();
        when(store.readableMemberCount(cid)).thenReturn(props.getMaxMembers());
        assertThatThrownBy(() -> svc.acceptInvitation(cid, invitee)).isInstanceOf(ForbiddenException.class).hasMessageContaining("full");
        verify(store, never()).decideInvitation(any(), any(), anyString());
    }

    @Test
    void aBannedPersonCannotAcceptAnOldInvitation() {
        UUID invitee = UUID.randomUUID();
        when(store.isBanned(cid, invitee)).thenReturn(true);
        assertThatThrownBy(() -> svc.acceptInvitation(cid, invitee)).isInstanceOf(ForbiddenException.class);
        verify(memberRepo, never()).insert(any());
    }

    // ────────────────────────── mute, counters, member list ──────────────────────────

    @Test
    void mutePresetsAndMentionsOnly() {
        UUID plain = UUID.randomUUID();
        ConversationMember me = member(plain, MemberRole.MEMBER, MemberStatus.ACTIVE, 2);
        when(memberRepo.findMember(cid, plain)).thenReturn(Optional.of(me));
        svc.mute(cid, plain, "8h", false);
        assertThat(me.getMutedUntil()).isBetween(LocalDateTime.now().plusHours(7), LocalDateTime.now().plusHours(9));
        svc.mute(cid, plain, "1w", true);
        assertThat(me.getMutedUntil()).isBetween(LocalDateTime.now().plusDays(6), LocalDateTime.now().plusDays(8));
        assertThat(me.isMentionsOnly()).isTrue();
        svc.mute(cid, plain, "always", false);
        assertThat(me.getMutedUntil().getYear()).isEqualTo(2100);
        svc.mute(cid, plain, null, false);
        assertThat(me.getMutedUntil()).isNull();
        assertThat(me.isMentionsOnly()).isFalse();
        assertThatThrownBy(() -> svc.mute(cid, plain, "forever-ish", false)).isInstanceOf(BadRequestException.class);
    }

    @Test
    void memberListOrdersOwnerAdminsThenMembersAndSearchesLooseSpellings() {
        UUID admin = UUID.randomUUID(), m1 = UUID.randomUUID(), m2 = UUID.randomUUID();
        when(memberRepo.findAllByConversation(cid)).thenReturn(List.of(
                member(m1, MemberRole.MEMBER, MemberStatus.ACTIVE, 5), member(admin, MemberRole.ADMIN, MemberStatus.ACTIVE, 9),
                member(owner, MemberRole.OWNER, MemberStatus.ACTIVE, 100), member(m2, MemberRole.MEMBER, MemberStatus.ACTIVE, 4),
                member(UUID.randomUUID(), MemberRole.MEMBER, MemberStatus.LEFT, 4)));
        when(userRepository.findActiveByIdIn(anyCollection())).thenAnswer(inv -> ((java.util.Collection<UUID>) inv.getArgument(0)).stream()
                .map(id -> User.builder().id(id).username("u" + id.toString().substring(0, 4))
                        .fname(id.equals(m1) ? "ڕێبوار" : id.equals(m2) ? "Aram" : "Sara").lname("X").build()).toList());
        when(mapper.toMember(any(), any())).thenAnswer(inv -> {
            ConversationMember cm = inv.getArgument(0);
            User u = inv.getArgument(1);
            return new MemberResponse(cm.getId().getUserId(), u == null ? null : u.getUsername(), u == null ? null : u.getFullName(),
                    cm.getRole().name(), cm.getStatus().name(), cm.getJoinedAt());
        });

        List<MemberResponse> all = svc.searchMembers(cid, owner, null, "ar", 30, 0);
        assertThat(all).extracting(MemberResponse::role).containsExactly("OWNER", "ADMIN", "MEMBER", "MEMBER");   // the one who left is not listed

        // the folded form finds a Sorani name typed with an Arabic keyboard (ڕێ → رى)
        List<MemberResponse> hit = svc.searchMembers(cid, owner, "ريبوار", "ar", 30, 0);
        assertThat(hit).extracting(MemberResponse::userId).containsExactly(m1);
    }

    @Test
    void settingsViewTellsAMemberWhatTheyMayDo() {
        UUID plain = UUID.randomUUID();
        when(memberRepo.findMember(cid, plain)).thenReturn(Optional.of(member(plain, MemberRole.MEMBER, MemberStatus.ACTIVE, 2)));
        var view = svc.settingsView(cid, plain);
        assertThat(view.myRole()).isEqualTo("MEMBER");
        assertThat(view.myPermissions()).containsEntry("sendMessages", true).containsEntry("changeSettings", false)
                .containsEntry("banMembers", false).containsEntry("mentionEveryone", false).containsEntry("viewAuditLog", false);
        assertThat(view.pendingJoinRequests()).isZero();
        assertThat(view.slowModeChoices()).containsExactly(0, 10, 30, 60, 300);
        var ownerView = svc.settingsView(cid, owner);
        assertThat(ownerView.myPermissions()).containsEntry("deleteGroup", true).containsEntry("approveJoinRequests", true);
    }

    @Test
    void aRestrictedMemberSeesTheSettingsButCannotPostMediaOrPolls() {
        UUID ro = UUID.randomUUID();
        when(memberRepo.findMember(cid, ro)).thenReturn(Optional.of(member(ro, MemberRole.MEMBER, MemberStatus.RESTRICTED, 2)));
        var view = svc.settingsView(cid, ro);
        assertThat(view.myPermissions()).containsEntry("sendMessages", false).containsEntry("sendMedia", false).containsEntry("createPolls", false);
    }

    @Test
    void anOutsiderCannotReadTheSettings() {
        assertThatThrownBy(() -> svc.settingsView(cid, UUID.randomUUID())).isInstanceOf(ForbiddenException.class);
    }

    @Test
    void auditLogIsAdminOnlyAndBoundedToTheRetentionWindow() {
        UUID plain = UUID.randomUUID();
        when(memberRepo.findMember(cid, plain)).thenReturn(Optional.of(member(plain, MemberRole.MEMBER, MemberStatus.ACTIVE, 2)));
        assertThatThrownBy(() -> svc.auditLog(cid, plain, null, 50)).isInstanceOf(ForbiddenException.class);
        when(store.auditPage(eq(cid), any(), anyInt(), any())).thenReturn(List.of());
        svc.auditLog(cid, owner, null, 500);                       // limit is clamped
        ArgumentCaptor<LocalDateTime> since = ArgumentCaptor.forClass(LocalDateTime.class);
        ArgumentCaptor<Integer> limit = ArgumentCaptor.forClass(Integer.class);
        verify(store).auditPage(eq(cid), any(), limit.capture(), since.capture());
        assertThat(limit.getValue()).isEqualTo(100);
        assertThat(since.getValue()).isBetween(LocalDateTime.now().minusDays(91), LocalDateTime.now().minusDays(89));
    }
    // ────────────────────────── BF1: live location stops on leaving ──────────────────────────

    @Test
    void removingOrBanningAMemberStopsTheirLiveLocationHere() {
        ak.dev.nibras.app.chat.attachments.ChatMediaLifecycle lifecycle = org.mockito.Mockito.mock(ak.dev.nibras.app.chat.attachments.ChatMediaLifecycle.class);
        svc.setMediaLifecycle(lifecycle);
        UUID target = UUID.randomUUID(), banned = UUID.randomUUID();
        when(memberRepo.findMember(cid, target)).thenReturn(Optional.of(member(target, MemberRole.MEMBER, MemberStatus.ACTIVE, 3)));
        when(memberRepo.findMember(cid, banned)).thenReturn(Optional.of(member(banned, MemberRole.MEMBER, MemberStatus.ACTIVE, 3)));
        svc.remove(cid, owner, target, false, null);
        svc.remove(cid, owner, banned, true, "spam");
        verify(lifecycle).onLeftConversation(target, cid);
        verify(lifecycle).onLeftConversation(banned, cid);
    }

    @Test
    void leavingStopsTheLeaversLiveLocationAndAnEmptiedGroupEndsEveryShare() {
        ak.dev.nibras.app.chat.attachments.ChatMediaLifecycle lifecycle = org.mockito.Mockito.mock(ak.dev.nibras.app.chat.attachments.ChatMediaLifecycle.class);
        svc.setMediaLifecycle(lifecycle);
        UUID leaver = UUID.randomUUID();
        when(memberRepo.findMember(cid, leaver)).thenReturn(Optional.of(member(leaver, MemberRole.MEMBER, MemberStatus.ACTIVE, 3)));
        svc.leave(cid, leaver, false, null);
        verify(lifecycle).onLeftConversation(leaver, cid);

        when(store.memberBriefs(cid)).thenReturn(List.of());            // the owner is the last one
        svc.leave(cid, owner, false, null);
        verify(lifecycle).onLeftConversation(owner, cid);
        verify(lifecycle).onConversationDeleted(cid);
    }
}
