package ak.dev.nibras.app.chat.group;

import ak.dev.nibras.app.chat.cassandra.repository.MessageByConversationRepository;
import ak.dev.nibras.app.chat.dto.GroupSettings;
import ak.dev.nibras.app.chat.dto.response.ConversationResponse;
import ak.dev.nibras.app.chat.dto.response.JoinByTokenResponse;
import ak.dev.nibras.app.chat.dto.response.MemberResponse;
import ak.dev.nibras.app.chat.entity.Conversation;
import ak.dev.nibras.app.chat.entity.ConversationInvite;
import ak.dev.nibras.app.chat.entity.ConversationMember;
import ak.dev.nibras.app.chat.enums.GroupAction;
import ak.dev.nibras.app.chat.enums.MemberRole;
import ak.dev.nibras.app.chat.enums.MemberStatus;
import ak.dev.nibras.app.chat.enums.SystemEventType;
import ak.dev.nibras.app.chat.group.GroupRules.AddFacts;
import ak.dev.nibras.app.chat.group.GroupRules.AddOutcome;
import ak.dev.nibras.app.chat.mapper.ChatMapper;
import ak.dev.nibras.app.chat.permission.ChatRelationshipService;
import ak.dev.nibras.app.chat.permission.GroupPermissions;
import ak.dev.nibras.app.chat.realtime.ChatRealtimeBroadcaster;
import ak.dev.nibras.app.chat.realtime.ChatRealtimeEvent;
import ak.dev.nibras.app.chat.realtime.ChatRealtimeEventType;
import ak.dev.nibras.app.chat.repository.ConversationInviteRepository;
import ak.dev.nibras.app.chat.repository.ConversationMemberRepository;
import ak.dev.nibras.app.chat.repository.ConversationRepository;
import ak.dev.nibras.app.chat.service.ChatNotificationService;
import ak.dev.nibras.app.chat.service.ConversationService;
import ak.dev.nibras.app.chat.service.SystemMessageService;
import ak.dev.nibras.app.chat.util.ChatBuckets;
import ak.dev.nibras.app.common.exception.BadRequestException;
import ak.dev.nibras.app.common.exception.ForbiddenException;
import ak.dev.nibras.app.common.exception.ResourceNotFoundException;
import ak.dev.nibras.app.search.text.TextNormalizer;
import ak.dev.nibras.app.user.entity.User;
import ak.dev.nibras.app.user.repository.UserRepository;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.text.Collator;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Everything the spec's §7 adds on top of the legacy group chat: add-member outcomes that honour each person's
 * "who can add me" setting, 3-day invitations, previously-left confirmation, bans, join requests and approval-only
 * links, the group-full limit, owner succession on leave (quiet leave included), the history floor, the member list,
 * the audit log, mute presets and badge counters.
 *
 * <p>All the DECISIONS live in {@link GroupRules} (pure, table-tested); this class gathers facts, applies the answer,
 * and emits the system message / audit row / realtime event / notification that goes with it. Failures toward people
 * who must not learn why (blocked, banned) are deliberately NEUTRAL.</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class GroupGovernanceService {

    private final GroupProperties props;
    private final GroupStore store;
    private final ConversationRepository conversationRepo;
    private final ConversationMemberRepository memberRepo;
    private final ConversationInviteRepository inviteRepo;
    private final MessageByConversationRepository messageRepo;
    private final SystemMessageService systemMessages;
    private final ChatNotificationService notifications;
    private final ChatRealtimeBroadcaster broadcaster;
    private final ChatRelationshipService relationships;
    private final UserRepository userRepository;
    private final ConversationService conversationService;
    private final ChatMapper mapper;
    private final ObjectMapper objectMapper;

    /** BF1: stops live-location shares the moment someone leaves / is removed / banned (spec §6.4). Optional for tests. */
    private ak.dev.nibras.app.chat.attachments.ChatMediaLifecycle mediaLifecycle;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setMediaLifecycle(@org.springframework.context.annotation.Lazy ak.dev.nibras.app.chat.attachments.ChatMediaLifecycle mediaLifecycle) {
        this.mediaLifecycle = mediaLifecycle;
    }

    /** Runs after commit (or now, outside a transaction); never throws into the membership change. */
    private void afterCommit(Runnable r) {
        Runnable safe = () -> {
            try { r.run(); } catch (RuntimeException e) { log.warn("[GROUP] media lifecycle hook failed: {}", e.toString()); }
        };
        if (org.springframework.transaction.support.TransactionSynchronizationManager.isSynchronizationActive()) {
            org.springframework.transaction.support.TransactionSynchronizationManager.registerSynchronization(
                    new org.springframework.transaction.support.TransactionSynchronization() {
                        @Override public void afterCommit() { safe.run(); }
                    });
        } else {
            safe.run();
        }
    }

    private void onLeft(UUID cid, UUID userId) {
        if (mediaLifecycle != null) afterCommit(() -> mediaLifecycle.onLeftConversation(userId, cid));
    }

    // ── error codes (stable API) ─────────────────────────────────────────────
    public static final String GROUP_FULL = "GROUP_FULL";
    public static final String NOT_A_MEMBER = "NOT_A_MEMBER";
    public static final String ADMINS_ONLY = "ADMINS_ONLY";
    public static final String INVITE_INVALID = "INVITE_INVALID";
    public static final String INVITATION_INVALID = "INVITATION_INVALID";

    // ═════════════════════════════════════════════════════════════════════════
    //  Adding members
    // ═════════════════════════════════════════════════════════════════════════

    /** What happened to each candidate. {@code notAdded} is a COUNT on purpose: it never says who or why (blocks, bans, unknown ids). */
    public record AddResult(List<UUID> added, List<UUID> invited, List<UUID> confirmationSent,
                            int alreadyMembers, int notAdded, boolean groupFull) {}

    @Transactional
    public AddResult addMembers(UUID cid, UUID actorId, List<UUID> userIds) {
        Conversation c = requireGroup(cid);
        ConversationMember actor = requireActive(cid, actorId);
        if (!GroupPermissions.can(actor.getRole(), GroupAction.ADD_MEMBERS, null, c.getGroupSettings())) {
            throw new ForbiddenException("Only admins can add members to this group.", ADMINS_ONLY);
        }
        LinkedHashSet<UUID> candidates = new LinkedHashSet<>(userIds == null ? List.of() : userIds);
        candidates.remove(actorId);
        Set<UUID> load = new LinkedHashSet<>(candidates);
        load.add(actorId);
        Map<UUID, User> users = userRepository.findActiveByIdIn(load).stream().collect(Collectors.toMap(User::getId, u -> u));
        Set<UUID> blocked = relationships.blockedEitherWayIds(actorId);
        Set<UUID> banned = new HashSet<>(store.bannedAmong(cid, candidates));
        Map<UUID, ConversationMember> existing = candidates.isEmpty() ? Map.of()
                : memberRepo.findMembersIn(cid, candidates).stream().collect(Collectors.toMap(m -> m.getId().getUserId(), m -> m));
        int remaining = Math.max(0, props.getMaxMembers() - store.readableMemberCount(cid));

        List<UUID> added = new ArrayList<>(), invited = new ArrayList<>(), confirmation = new ArrayList<>();
        int already = 0, refused = 0;
        boolean full = false;
        String actorLabel = label(users, actorId);

        for (UUID id : candidates) {
            ConversationMember ex = existing.get(id);
            AddOutcome outcome = GroupRules.decideAdd(new AddFacts(
                    users.containsKey(id), blocked.contains(id), banned.contains(id), remaining <= 0,
                    ex == null ? null : ex.getStatus(), store.hasPendingInvitation(cid, id),
                    GroupRules.AddPreference.parse(store.whoCanAddMe(id)), relationships.isConnected(actorId, id),
                    actor.isAdminOrOwner()));
            switch (outcome) {
                case ADD -> { addActive(c, id, "ADDED_BY_ADMIN", ex); remaining--; added.add(id); }
                case INVITE, CONFIRM_REJOIN -> {
                    boolean rejoin = outcome == AddOutcome.CONFIRM_REJOIN;
                    LocalDateTime expires = LocalDateTime.now().plusDays(props.getInvitationExpiryDays());
                    if (store.openInvitation(cid, id, actorId, rejoin ? "REJOIN" : "INVITE", expires)) {
                        notifications.notifyGroupInvitation(id, actorId, cid, c.getTitle(), actorLabel, rejoin);
                        broadcaster.broadcastTo(id, evt(ChatRealtimeEventType.INVITATION, cid, id, "INVITED", null));
                    }
                    (rejoin ? confirmation : invited).add(id);
                }
                case ALREADY -> already++;
                case GROUP_FULL -> full = true;
                case REFUSE_NEUTRAL -> refused++;
            }
        }
        if (!added.isEmpty()) {
            conversationRepo.adjustMemberCount(cid, added.size());
            Map<String, Object> p = new LinkedHashMap<>();
            p.put("actor", actorLabel);
            p.put("n", added.size());
            if (added.size() == 1) p.put("target", label(users, added.get(0)));
            sys(cid, SystemEventType.MEMBER_ADDED, actorId, "chat.group.member_added", p);
            List<UUID> actives = memberRepo.findActiveMemberIds(cid);
            for (UUID id : added) {
                notifications.notifyAddedToGroup(id, actorId, cid, c.getTitle(), actorLabel);
                emitMember(cid, id, "ADDED", MemberRole.MEMBER, actives);
            }
            audit(cid, actorId, "MEMBERS_ADDED", null, Map.of("count", added.size()));
        }
        return new AddResult(added, invited, confirmation, already, refused, full);
    }

    // ═════════════════════════════════════════════════════════════════════════
    //  Removing, banning, leaving
    // ═════════════════════════════════════════════════════════════════════════

    @Transactional
    public void remove(UUID cid, UUID actorId, UUID targetId, boolean ban, String reason) {
        Conversation c = requireGroup(cid);
        ConversationMember actor = requireActive(cid, actorId);
        ConversationMember target = memberRepo.findMember(cid, targetId).orElse(null);
        if (target == null && !ban) throw new ResourceNotFoundException("Member", "userId", targetId);
        if (target != null && target.isOwner()) {
            throw new ForbiddenException("The group owner cannot be removed.", "NOT_OWNER");
        }
        MemberRole targetRole = target == null ? MemberRole.MEMBER : target.getRole();
        GroupAction action = ban ? GroupAction.BAN_MEMBER : GroupAction.REMOVE_MEMBER;
        if (!GroupPermissions.can(actor.getRole(), action, targetRole, c.getGroupSettings())) {
            throw new ForbiddenException(targetRole != MemberRole.MEMBER
                    ? "Admins cannot act on other admins or the owner." : "Only admins can do that.",
                    targetRole != MemberRole.MEMBER ? "CANNOT_ACT_ON_ADMIN" : ADMINS_ONLY);
        }
        Map<UUID, User> users = userRepository.findActiveByIdIn(List.of(actorId, targetId)).stream()
                .collect(Collectors.toMap(User::getId, u -> u));
        boolean wasReadable = target != null && target.canRead();
        if (target != null && target.getStatus() != MemberStatus.REMOVED) {
            target.setStatus(MemberStatus.REMOVED);
            memberRepo.update(target);
            if (wasReadable) conversationRepo.adjustMemberCount(cid, -1);
        }
        if (ban) store.ban(cid, targetId, actorId, reason);
        onLeft(cid, targetId);
        // Pending asks from that person are void either way.
        store.decideRequest(cid, targetId, "DECLINED", actorId);
        store.decideInvitation(cid, targetId, "DECLINED");

        Map<String, Object> p = new LinkedHashMap<>();
        p.put("actor", label(users, actorId));
        p.put("target", label(users, targetId));
        sys(cid, ban ? SystemEventType.MEMBER_BANNED : SystemEventType.MEMBER_REMOVED, actorId,
                ban ? "chat.group.member_banned" : "chat.group.member_removed", p);
        emitMember(cid, targetId, ban ? "REMOVED" : "REMOVED", targetRole, memberRepo.findActiveMemberIds(cid));
        audit(cid, actorId, ban ? "MEMBER_BANNED" : "MEMBER_REMOVED", targetId, reason == null ? Map.of() : Map.of("reason", reason));
    }

    @Transactional
    public void unban(UUID cid, UUID actorId, UUID targetId) {
        Conversation c = requireGroup(cid);
        ConversationMember actor = requireActive(cid, actorId);
        if (!GroupPermissions.can(actor.getRole(), GroupAction.BAN_MEMBER, MemberRole.MEMBER, c.getGroupSettings())) {
            throw new ForbiddenException("Only admins can do that.", ADMINS_ONLY);
        }
        if (store.unban(cid, targetId)) audit(cid, actorId, "MEMBER_UNBANNED", targetId, Map.of());
    }

    public record BanView(UUID userId, String username, String fullName, UUID bannedBy, String reason, LocalDateTime createdAt) {}

    @Transactional(readOnly = true)
    public List<BanView> bans(UUID cid, UUID actorId) {
        Conversation c = requireGroup(cid);
        ConversationMember actor = requireActive(cid, actorId);
        if (!GroupPermissions.can(actor.getRole(), GroupAction.BAN_MEMBER, MemberRole.MEMBER, c.getGroupSettings())) {
            throw new ForbiddenException("Only admins can do that.", ADMINS_ONLY);
        }
        List<GroupStore.BanRow> rows = store.bans(cid);
        Map<UUID, User> users = userMap(rows.stream().map(GroupStore.BanRow::userId).toList());
        return rows.stream().map(b -> {
            User u = users.get(b.userId());
            return new BanView(b.userId(), u == null ? null : u.getUsername(), u == null ? null : u.getFullName(),
                    b.bannedBy(), b.reason(), b.createdAt());
        }).toList();
    }

    public record LeaveResult(boolean groupDeleted, UUID newOwnerId) {}

    /**
     * Leave. A plain member just leaves. The OWNER may name a successor; otherwise the longest-serving active admin
     * inherits, then the longest-serving active member; if nobody is left the group is deleted (§7.1). A quiet leave
     * tells only the admins instead of posting in the timeline (§7.2).
     */
    @Transactional
    public LeaveResult leave(UUID cid, UUID userId, boolean quiet, UUID successorId) {
        Conversation c = requireGroup(cid);
        ConversationMember me = requireActive(cid, userId);
        MemberRole roleBefore = me.getRole();
        UUID newOwner = null;
        boolean deleted = false;

        if (me.isOwner()) {
            List<GroupRules.MemberFact> facts = store.memberBriefs(cid).stream()
                    .map(m -> new GroupRules.MemberFact(m.userId(), MemberRole.valueOf(m.role()), MemberStatus.valueOf(m.status()), m.joinedAt()))
                    .toList();
            UUID chosen = null;
            if (successorId != null) {
                chosen = facts.stream().filter(f -> f.userId().equals(successorId) && f.status() == MemberStatus.ACTIVE
                        && !f.userId().equals(userId)).map(GroupRules.MemberFact::userId).findFirst()
                        .orElseThrow(() -> new BadRequestException("The chosen new owner is not an active member."));
            } else {
                chosen = GroupRules.chooseSuccessor(userId, facts).orElse(null);
            }
            if (chosen == null) {
                deleted = true;
            } else {
                ConversationMember next = memberRepo.findMember(cid, chosen).orElseThrow();
                next.setRole(MemberRole.OWNER);
                memberRepo.update(next);
                c.setOwnerId(chosen);
                newOwner = chosen;
            }
        }
        me.setStatus(MemberStatus.LEFT);
        me.setRole(MemberRole.MEMBER);
        memberRepo.update(me);
        onLeft(cid, userId);
        store.markQuietLeft(cid, userId, quiet);
        conversationRepo.adjustMemberCount(cid, -1);
        if (newOwner != null) {
            // owner id lives on the conversation row: a narrow save after the counter update would overwrite it, so
            // re-read and set only the owner.
            Conversation fresh = conversationRepo.findById(cid).orElse(c);
            fresh.setOwnerId(newOwner);
            conversationRepo.save(fresh);
        }
        Map<UUID, User> users = userMap(java.util.stream.Stream.of(userId, newOwner).filter(java.util.Objects::nonNull).toList());
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("actor", label(users, userId));
        if (newOwner != null) {
            Map<String, Object> o = new LinkedHashMap<>();
            o.put("actor", label(users, userId));
            o.put("target", label(users, newOwner));
            sys(cid, SystemEventType.OWNERSHIP_TRANSFERRED, userId, "chat.group.ownership_transferred", o);
            emitMember(cid, newOwner, "PROMOTED", MemberRole.OWNER, memberRepo.findActiveMemberIds(cid));
        }
        if (quiet) {
            // Only admins hear about it: a realtime nudge to the staff, nothing in the timeline.
            List<UUID> staff = memberRepo.findActiveMemberIds(cid).stream().filter(id -> isStaff(cid, id)).toList();
            broadcaster.broadcast(staff, evt(ChatRealtimeEventType.MEMBER_CHANGED, cid, userId, "LEFT", roleBefore));
        } else if (!deleted) {
            sys(cid, SystemEventType.MEMBER_LEFT, userId, "chat.group.member_left", p);
        }
        emitMember(cid, userId, "LEFT", roleBefore, quiet ? null : memberRepo.findActiveMemberIds(cid));
        audit(cid, userId, quiet ? "MEMBER_LEFT_QUIET" : "MEMBER_LEFT", userId, newOwner == null ? Map.of() : Map.of("newOwner", newOwner.toString()));
        if (deleted) {
            if (mediaLifecycle != null) afterCommit(() -> mediaLifecycle.onConversationDeleted(cid));
            conversationRepo.softDelete(cid, LocalDateTime.now());
            audit(cid, userId, "GROUP_DELETED_EMPTY", null, Map.of());
        }
        return new LeaveResult(deleted, newOwner);
    }

    private boolean isStaff(UUID cid, UUID userId) {
        return memberRepo.findMember(cid, userId).map(ConversationMember::isAdminOrOwner).orElse(false);
    }

    // ═════════════════════════════════════════════════════════════════════════
    //  Invitations (the invitee's side)
    // ═════════════════════════════════════════════════════════════════════════

    public record InvitationView(UUID conversationId, String groupTitle, UUID inviterId, String inviterUsername,
                                 String kind, LocalDateTime expiresAt) {}

    @Transactional(readOnly = true)
    public List<InvitationView> myInvitations(UUID userId) {
        List<GroupStore.InvitationRow> rows = store.pendingInvitationsFor(userId);
        Map<UUID, User> inviters = userMap(rows.stream().map(GroupStore.InvitationRow::inviterId).distinct().toList());
        return rows.stream().map(r -> {
            Conversation c = conversationRepo.findById(r.conversationId()).filter(x -> x.getDeletedAt() == null).orElse(null);
            if (c == null) return null;
            User inv = inviters.get(r.inviterId());
            return new InvitationView(r.conversationId(), c.getTitle(), r.inviterId(),
                    inv == null ? null : inv.getUsername(), r.kind(), r.expiresAt());
        }).filter(java.util.Objects::nonNull).toList();
    }

    @Transactional
    public ConversationResponse acceptInvitation(UUID cid, UUID userId) {
        Conversation c = requireGroup(cid);
        if (store.isBanned(cid, userId)) throw new ForbiddenException("This invitation is no longer valid.", INVITATION_INVALID);
        // Check capacity BEFORE consuming the invitation: a full group must leave it pending, not burn it.
        if (store.readableMemberCount(cid) >= props.getMaxMembers()) {
            throw new ForbiddenException("This group is full.", GROUP_FULL);
        }
        if (!store.decideInvitation(cid, userId, "ACCEPTED")) {
            throw new ForbiddenException("This invitation is no longer valid.", INVITATION_INVALID);
        }
        ConversationMember ex = memberRepo.findMember(cid, userId).orElse(null);
        if (ex == null || ex.getStatus() == MemberStatus.LEFT || ex.getStatus() == MemberStatus.REMOVED) {
            addActive(c, userId, "INVITATION", ex);
            conversationRepo.adjustMemberCount(cid, 1);
            announceJoin(c, userId);
        }
        return conversationService.get(cid, userId);
    }

    @Transactional
    public void declineInvitation(UUID cid, UUID userId) {
        store.decideInvitation(cid, userId, "DECLINED");
    }

    // ═════════════════════════════════════════════════════════════════════════
    //  Joining by link, and join requests
    // ═════════════════════════════════════════════════════════════════════════

    /** Public preview of a link: name, photo, description, member count — nothing that needs membership. */
    public record InvitePreview(UUID conversationId, String title, String description, String avatarKey,
                                int memberCount, boolean requiresApproval, boolean full) {}

    @Transactional(readOnly = true)
    public InvitePreview preview(String token) {
        ConversationInvite invite = inviteRepo.findByTokenHash(sha256(token)).filter(ConversationInvite::isUsable)
                .orElseThrow(() -> new ForbiddenException("This invite link is invalid or has expired.", INVITE_INVALID));
        Conversation c = conversationRepo.findById(invite.getConversationId()).filter(x -> x.getDeletedAt() == null)
                .orElseThrow(() -> new ForbiddenException("This invite link is invalid or has expired.", INVITE_INVALID));
        boolean approval = approvalNeeded(c, invite);
        return new InvitePreview(c.getId(), c.getTitle(), c.getDescription(), c.getAvatarKey(), c.getMemberCount(),
                approval, c.getMemberCount() >= props.getMaxMembers());
    }

    private boolean approvalNeeded(Conversation c, ConversationInvite invite) {
        GroupSettings s = c.getGroupSettings();
        return (s != null && s.effRequireJoinApproval()) || store.inviteRequiresApproval(invite.getId());
    }

    @Transactional
    public JoinByTokenResponse join(UUID userId, String token) {
        ConversationInvite invite = inviteRepo.findByTokenHash(sha256(token)).filter(ConversationInvite::isUsable)
                .orElseThrow(() -> new ForbiddenException("This invite link is invalid or has expired.", INVITE_INVALID));
        Conversation c = conversationRepo.findById(invite.getConversationId()).filter(x -> x.getDeletedAt() == null)
                .orElseThrow(() -> new ForbiddenException("This invite link is invalid or has expired.", INVITE_INVALID));
        // A banned person gets the SAME neutral answer as a dead link (§7.4).
        if (store.isBanned(c.getId(), userId)) {
            throw new ForbiddenException("This invite link is invalid or has expired.", INVITE_INVALID);
        }
        ConversationMember ex = memberRepo.findMember(c.getId(), userId).orElse(null);
        if (ex != null && (ex.getStatus() == MemberStatus.ACTIVE || ex.getStatus() == MemberStatus.RESTRICTED)) {
            return new JoinByTokenResponse("JOINED", conversationService.get(c.getId(), userId));
        }
        if (store.readableMemberCount(c.getId()) >= props.getMaxMembers()) {
            throw new ForbiddenException("This group is full.", GROUP_FULL);
        }
        if (approvalNeeded(c, invite)) {
            boolean fresh = store.openJoinRequest(c.getId(), userId, invite.getId());
            if (fresh) notifyAdminsOfRequest(c, userId);
            return new JoinByTokenResponse("REQUESTED", null);
        }
        if (inviteRepo.consumeUse(invite.getId()) == 0) {
            throw new ForbiddenException("This invite link is invalid or has expired.", INVITE_INVALID);
        }
        addActive(c, userId, "INVITE_LINK", ex);
        conversationRepo.adjustMemberCount(c.getId(), 1);
        announceJoin(c, userId);
        return new JoinByTokenResponse("JOINED", conversationService.get(c.getId(), userId));
    }

    public record JoinRequestView(UUID userId, String username, String fullName, LocalDateTime createdAt) {}

    @Transactional(readOnly = true)
    public List<JoinRequestView> joinRequests(UUID cid, UUID actorId) {
        requireApprover(cid, actorId);
        List<GroupStore.JoinRequestRow> rows = store.pendingRequests(cid, props.getJoinRequestPendingMax());
        Map<UUID, User> users = userMap(rows.stream().map(GroupStore.JoinRequestRow::userId).toList());
        return rows.stream().map(r -> {
            User u = users.get(r.userId());
            return new JoinRequestView(r.userId(), u == null ? null : u.getUsername(), u == null ? null : u.getFullName(), r.createdAt());
        }).toList();
    }

    @Transactional
    public void approveRequest(UUID cid, UUID actorId, UUID userId) {
        Conversation c = requireApprover(cid, actorId);
        if (store.isBanned(cid, userId)) {
            store.decideRequest(cid, userId, "DECLINED", actorId);
            throw new BadRequestException("This person is banned from the group.");
        }
        if (store.readableMemberCount(cid) >= props.getMaxMembers()) throw new ForbiddenException("This group is full.", GROUP_FULL);
        if (!store.decideRequest(cid, userId, "APPROVED", actorId)) return;   // already decided: idempotent
        ConversationMember ex = memberRepo.findMember(cid, userId).orElse(null);
        if (ex == null || ex.getStatus() == MemberStatus.LEFT || ex.getStatus() == MemberStatus.REMOVED) {
            addActive(c, userId, "JOIN_REQUEST", ex);
            conversationRepo.adjustMemberCount(cid, 1);
            announceJoin(c, userId);
        }
        notifications.notifyJoinDecision(userId, actorId, cid, c.getTitle(), true);
        audit(cid, actorId, "JOIN_APPROVED", userId, Map.of());
    }

    @Transactional
    public void declineRequest(UUID cid, UUID actorId, UUID userId) {
        Conversation c = requireApprover(cid, actorId);
        if (store.decideRequest(cid, userId, "DECLINED", actorId)) {
            notifications.notifyJoinDecision(userId, actorId, cid, c.getTitle(), false);
            audit(cid, actorId, "JOIN_DECLINED", userId, Map.of());
        }
    }

    @Transactional
    public void cancelMyRequest(UUID cid, UUID userId) {
        store.decideRequest(cid, userId, "CANCELLED", userId);
    }

    private Conversation requireApprover(UUID cid, UUID actorId) {
        Conversation c = requireGroup(cid);
        ConversationMember actor = requireActive(cid, actorId);
        if (!GroupPermissions.can(actor.getRole(), GroupAction.APPROVE_JOIN, null, c.getGroupSettings())) {
            throw new ForbiddenException("Only admins can do that.", ADMINS_ONLY);
        }
        return c;
    }

    private void notifyAdminsOfRequest(Conversation c, UUID requesterId) {
        Map<UUID, User> u = userMap(List.of(requesterId));
        String label = label(u, requesterId);
        for (UUID id : memberRepo.findActiveMemberIds(c.getId())) {
            if (isStaff(c.getId(), id)) {
                notifications.notifyJoinRequest(id, requesterId, c.getId(), c.getTitle(), label);
                broadcaster.broadcastTo(id, evt(ChatRealtimeEventType.JOIN_REQUEST, c.getId(), requesterId, "REQUESTED", null));
            }
        }
    }

    // ═════════════════════════════════════════════════════════════════════════
    //  Shared mechanics
    // ═════════════════════════════════════════════════════════════════════════

    /** Makes {@code userId} an ACTIVE member, stamping the history floor the group's history rule gives a newcomer. */
    private void addActive(Conversation c, UUID userId, String source, ConversationMember existing) {
        long floor = historyFloorFor(c);
        if (existing != null) {
            existing.setStatus(MemberStatus.ACTIVE);
            existing.setRole(MemberRole.MEMBER);
            existing.setJoinSource(source);
            existing.setHistoryFromMessageId(floor);
            memberRepo.update(existing);
            store.markQuietLeft(c.getId(), userId, false);
        } else {
            memberRepo.insert(ConversationMember.of(c, userId, MemberRole.MEMBER, source, floor));
        }
    }

    private void announceJoin(Conversation c, UUID userId) {
        Map<UUID, User> u = userMap(List.of(userId));
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("actor", label(u, userId));
        sys(c.getId(), SystemEventType.MEMBER_JOINED, userId, "chat.group.member_joined", p);
        emitMember(c.getId(), userId, "ADDED", MemberRole.MEMBER, memberRepo.findActiveMemberIds(c.getId()));
        audit(c.getId(), userId, "MEMBER_JOINED", userId, Map.of());
    }

    /** The first message id a newcomer may read under the group's history mode (§7.3). */
    public long historyFloorFor(Conversation c) {
        GroupSettings s = c.getGroupSettings();
        HistoryMode mode = s == null ? HistoryMode.ALL : s.effHistoryMode();
        if (mode == HistoryMode.ALL) return 0L;
        long last = c.getLastMessageId() == null ? 0L : c.getLastMessageId();
        if (mode == HistoryMode.OFF) return GroupRules.historyFloor(mode, List.of(), last);
        return GroupRules.historyFloor(mode, newestMessageIds(c.getId(), c.getLastMessageId(), 50), last);
    }

    /** Newest-first message ids of a conversation, walking the time buckets backwards (bounded). */
    List<Long> newestMessageIds(UUID cid, Long lastMessageId, int wanted) {
        if (lastMessageId == null) return List.of();
        List<Long> ids = new ArrayList<>(wanted);
        int bucket = ChatBuckets.bucketOf(lastMessageId);
        for (int i = 0; i < 80 && ids.size() < wanted && bucket >= 0; i++, bucket--) {
            messageRepo.firstPage(cid, bucket, wanted - ids.size()).forEach(m -> ids.add(m.getMessageId()));
        }
        return ids;
    }

    // ═════════════════════════════════════════════════════════════════════════
    //  Settings view, members, audit, mute, counters
    // ═════════════════════════════════════════════════════════════════════════

    /** Effective settings plus what the CALLER may do — clients grey out controls from this, the server still enforces. */
    public record SettingsView(Map<String, Object> settings, Map<String, Boolean> myPermissions, String myRole,
                               int memberCount, int maxMembers, int pendingJoinRequests, List<Integer> slowModeChoices,
                               List<Integer> disappearingChoices) {}

    @Transactional(readOnly = true)
    public SettingsView settingsView(UUID cid, UUID viewerId) {
        Conversation c = requireGroup(cid);
        ConversationMember me = memberRepo.findMember(cid, viewerId).filter(ConversationMember::canRead)
                .orElseThrow(() -> new ForbiddenException("You are not a member of this conversation.", NOT_A_MEMBER));
        GroupSettings s = c.getGroupSettings() == null ? GroupSettings.defaults() : c.getGroupSettings();
        Map<String, Object> eff = new LinkedHashMap<>();
        eff.put("announcementMode", s.isAnnouncementMode());
        eff.put("whoCanAddMembers", s.getWhoCanAddMembers());
        eff.put("whoCanEditInfo", s.getWhoCanEditInfo());
        eff.put("whoCanPin", s.getWhoCanPin());
        eff.put("whoCanSendMedia", s.effSendMedia());
        eff.put("whoCanSendLinks", s.effSendLinks());
        eff.put("whoCanCreatePolls", s.effCreatePolls());
        eff.put("whoCanShareInvite", s.effShareInvite());
        eff.put("requireJoinApproval", s.effRequireJoinApproval());
        eff.put("slowModeSeconds", s.getSlowModeSeconds());
        eff.put("newMemberRestrictMinutes", s.effNewMemberRestrictMinutes());
        eff.put("historyMode", s.effHistoryMode());
        eff.put("adminsCanPromote", s.isAdminsCanPromote());
        eff.put("disappearingSeconds", c.getDisappearingSeconds());
        Map<String, Boolean> perms = new LinkedHashMap<>();
        MemberRole r = me.getRole();
        boolean canWrite = me.isActive();
        perms.put("sendMessages", canWrite && GroupPermissions.can(r, GroupAction.SEND_MESSAGE, null, s));
        perms.put("sendMedia", canWrite && GroupPermissions.can(r, GroupAction.SEND_MEDIA, null, s));
        perms.put("sendLinks", canWrite && GroupPermissions.can(r, GroupAction.SEND_LINKS, null, s));
        perms.put("createPolls", canWrite && GroupPermissions.can(r, GroupAction.CREATE_POLL, null, s));
        perms.put("addMembers", canWrite && GroupPermissions.can(r, GroupAction.ADD_MEMBERS, null, s));
        perms.put("editInfo", canWrite && GroupPermissions.can(r, GroupAction.EDIT_INFO, null, s));
        perms.put("pinMessages", canWrite && GroupPermissions.can(r, GroupAction.PIN_MESSAGE, null, s));
        perms.put("createInviteLink", canWrite && GroupPermissions.can(r, GroupAction.CREATE_INVITE, null, s));
        perms.put("resetInviteLink", canWrite && GroupPermissions.can(r, GroupAction.RESET_INVITE_LINK, null, s));
        perms.put("changeSettings", canWrite && GroupPermissions.can(r, GroupAction.CHANGE_SETTINGS, null, s));
        perms.put("deleteAnyMessage", canWrite && GroupPermissions.can(r, GroupAction.DELETE_ANY_MESSAGE, null, s));
        perms.put("banMembers", canWrite && GroupPermissions.can(r, GroupAction.BAN_MEMBER, MemberRole.MEMBER, s));
        perms.put("approveJoinRequests", canWrite && GroupPermissions.can(r, GroupAction.APPROVE_JOIN, null, s));
        perms.put("mentionEveryone", canWrite && GroupPermissions.can(r, GroupAction.MENTION_EVERYONE, null, s));
        perms.put("viewAuditLog", canWrite && GroupPermissions.can(r, GroupAction.VIEW_AUDIT_LOG, null, s));
        perms.put("transferOwnership", canWrite && GroupPermissions.can(r, GroupAction.TRANSFER_OWNERSHIP, null, s));
        perms.put("deleteGroup", canWrite && GroupPermissions.can(r, GroupAction.DELETE_GROUP, null, s));
        int pending = perms.get("approveJoinRequests") ? store.pendingRequestCount(cid) : 0;
        return new SettingsView(eff, perms, r.name(), c.getMemberCount(), props.getMaxMembers(), pending,
                props.getSlowModeSeconds(), props.getDisappearingSeconds());
    }

    /**
     * Searchable member list with correct ordering: owner first, then admins, then members; names are compared with a
     * script-aware collator over the folded form so Arabic, Sorani and Latin Kurmanji names sort the way readers expect.
     */
    @Transactional(readOnly = true)
    public List<MemberResponse> searchMembers(UUID cid, UUID viewerId, String q, String lang, int limit, int offset) {
        requireGroup(cid);
        memberRepo.findMember(cid, viewerId).filter(ConversationMember::canRead)
                .orElseThrow(() -> new ForbiddenException("You are not a member of this conversation.", NOT_A_MEMBER));
        List<ConversationMember> rows = memberRepo.findAllByConversation(cid).stream().filter(ConversationMember::canRead).toList();
        Map<UUID, User> users = userMap(rows.stream().map(m -> m.getId().getUserId()).toList());
        String needle = q == null ? "" : TextNormalizer.loose(q);
        Collator coll = Collator.getInstance(Locale.forLanguageTag(lang == null || lang.isBlank() ? "ar" : "ckb".equals(lang) || "kmr".equals(lang) ? "ar" : lang));
        coll.setStrength(Collator.PRIMARY);
        Comparator<ConversationMember> order = Comparator
                .comparingInt((ConversationMember m) -> m.getRole().ordinal())
                .thenComparing(m -> {
                    User u = users.get(m.getId().getUserId());
                    return u == null ? "" : TextNormalizer.loose(u.getFullName() + " " + u.getUsername());
                }, coll);
        return rows.stream()
                .filter(m -> {
                    if (needle.isEmpty()) return true;
                    User u = users.get(m.getId().getUserId());
                    return u != null && TextNormalizer.loose(u.getFullName() + " " + u.getUsername()).contains(needle);
                })
                .sorted(order).skip(Math.max(0, offset)).limit(Math.min(Math.max(1, limit), 100))
                .map(m -> mapper.toMember(m, users.get(m.getId().getUserId()))).toList();
    }

    public record AuditView(long id, UUID actorId, String action, UUID targetId, Object details, LocalDateTime createdAt) {}

    @Transactional(readOnly = true)
    public List<AuditView> auditLog(UUID cid, UUID actorId, Long beforeId, int limit) {
        Conversation c = requireGroup(cid);
        ConversationMember actor = requireActive(cid, actorId);
        if (!GroupPermissions.can(actor.getRole(), GroupAction.VIEW_AUDIT_LOG, null, c.getGroupSettings())) {
            throw new ForbiddenException("Only admins can do that.", ADMINS_ONLY);
        }
        LocalDateTime since = LocalDateTime.now().minusDays(props.getAuditRetentionDays());
        return store.auditPage(cid, beforeId, Math.min(Math.max(1, limit), 100), since).stream()
                .map(a -> new AuditView(a.id(), a.actorId(), a.action(), a.targetId(), parse(a.detailsJson()), a.createdAt())).toList();
    }

    /** Mute presets (§7.5): 8 hours, 1 week, always — optionally "mentions only". {@code null} preset unmutes. */
    @Transactional
    public void mute(UUID cid, UUID userId, String preset, boolean mentionsOnly) {
        ConversationMember me = memberRepo.findMember(cid, userId).filter(ConversationMember::canRead)
                .orElseThrow(() -> new ForbiddenException("You are not a member of this conversation.", NOT_A_MEMBER));
        LocalDateTime until = switch (preset == null ? "" : preset.toLowerCase(Locale.ROOT)) {
            case "8h" -> LocalDateTime.now().plusHours(8);
            case "1w" -> LocalDateTime.now().plusWeeks(1);
            case "always" -> LocalDateTime.of(2100, 1, 1, 0, 0);
            case "" -> null;
            default -> throw new BadRequestException("Unknown mute preset (use 8h, 1w or always).");
        };
        me.setMutedUntil(until);
        me.setMentionsOnly(mentionsOnly);
        memberRepo.update(me);
    }

    public record CountersView(int unread, int mentions, Long firstMentionMessageId, long lastReadMessageId) {}

    /** Unread, mention count and the two jump targets ("first unread" is just after {@code lastReadMessageId}). */
    @Transactional(readOnly = true)
    public CountersView counters(UUID cid, UUID userId) {
        GroupStore.Counters c = store.counters(cid, userId)
                .orElseThrow(() -> new ForbiddenException("You are not a member of this conversation.", NOT_A_MEMBER));
        return new CountersView(c.unread(), c.mentions(), c.firstMentionMessageId(), c.lastReadMessageId());
    }

    // ═════════════════════════════════════════════════════════════════════════
    //  helpers
    // ═════════════════════════════════════════════════════════════════════════

    public void audit(UUID cid, UUID actor, String action, UUID target, Map<String, ?> details) {
        try {
            store.audit(cid, actor, action, target, objectMapper.writeValueAsString(details == null ? Map.of() : details));
        } catch (Exception e) {
            log.warn("[GROUP] audit write failed for {} {}: {}", cid, action, e.getMessage());   // never fail the action over its log
        }
    }

    private void sys(UUID cid, SystemEventType type, UUID actor, String key, Map<String, ?> params) {
        systemMessages.write(cid, type, actor, GroupI18n.english(key, params), GroupI18n.paramsJson(key, params), null, null);
    }

    private void emitMember(UUID cid, UUID userId, String change, MemberRole role, List<UUID> groupRecipients) {
        ChatRealtimeEvent legacy = evt(ChatRealtimeEventType.MEMBER_CHANGED, cid, userId, change, role);
        boolean gone = change.equals("REMOVED") || change.equals("LEFT");
        ChatRealtimeEvent typed = evt(change.equals("ADDED") ? ChatRealtimeEventType.MEMBER_ADDED
                : gone ? ChatRealtimeEventType.MEMBER_REMOVED : ChatRealtimeEventType.MEMBER_CHANGED, cid, userId, change, role);
        if (groupRecipients != null) {
            broadcaster.broadcast(groupRecipients, legacy);
            if (typed.getEventType() != ChatRealtimeEventType.MEMBER_CHANGED) broadcaster.broadcast(groupRecipients, typed);
        }
        broadcaster.broadcastTo(userId, legacy);   // the affected person must hear it even after losing access
        if (typed.getEventType() != ChatRealtimeEventType.MEMBER_CHANGED) broadcaster.broadcastTo(userId, typed);
    }

    private static ChatRealtimeEvent evt(ChatRealtimeEventType t, UUID cid, UUID userId, String change, MemberRole role) {
        return ChatRealtimeEvent.builder().eventType(t).conversationId(cid).userId(userId)
                .memberChange(change).role(role == null ? null : role.name()).build();
    }

    private Conversation requireGroup(UUID cid) {
        Conversation c = conversationRepo.findById(cid).filter(x -> x.getDeletedAt() == null)
                .orElseThrow(() -> new ResourceNotFoundException("Conversation", "id", cid));
        if (!c.isGroup()) throw new BadRequestException("This action only applies to group conversations.");
        return c;
    }

    private ConversationMember requireActive(UUID cid, UUID userId) {
        return memberRepo.findMember(cid, userId).filter(ConversationMember::isActive)
                .orElseThrow(() -> new ForbiddenException("You are not an active member of this conversation.", NOT_A_MEMBER));
    }

    private Map<UUID, User> userMap(Iterable<UUID> ids) {
        List<UUID> list = new ArrayList<>();
        ids.forEach(list::add);
        if (list.isEmpty()) return Map.of();
        return userRepository.findActiveByIdIn(list).stream().collect(Collectors.toMap(User::getId, Function.identity(), (a, b) -> a));
    }

    private static String label(Map<UUID, User> users, UUID id) {
        User u = users.get(id);
        return u != null ? "@" + u.getUsername() : "Someone";
    }

    private Object parse(String json) {
        try { return json == null ? Map.of() : objectMapper.readValue(json, Object.class); }
        catch (JsonProcessingException e) { return Map.of(); }
    }

    static String sha256(String s) {
        try {
            byte[] d = MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8));
            return java.util.HexFormat.of().formatHex(d);
        } catch (Exception e) {
            throw new BadRequestException("Could not process the invite token.");
        }
    }
}
