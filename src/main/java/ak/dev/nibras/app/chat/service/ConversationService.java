package ak.dev.nibras.app.chat.service;

import ak.dev.nibras.app.chat.dto.GroupSettings;
import ak.dev.nibras.app.chat.dto.request.CreateConversationRequest;
import ak.dev.nibras.app.chat.dto.request.UpdateConversationRequest;
import ak.dev.nibras.app.chat.dto.response.ConversationResponse;
import ak.dev.nibras.app.chat.dto.response.ParticipantSummary;
import ak.dev.nibras.app.chat.entity.Conversation;
import ak.dev.nibras.app.chat.entity.ConversationMember;
import ak.dev.nibras.app.chat.enums.ConversationType;
import ak.dev.nibras.app.chat.enums.GroupAction;
import ak.dev.nibras.app.chat.enums.MemberRole;
import ak.dev.nibras.app.chat.enums.SystemEventType;
import ak.dev.nibras.app.chat.mapper.ChatMapper;
import ak.dev.nibras.app.chat.permission.ChatRelationshipService;
import ak.dev.nibras.app.chat.permission.GroupPermissions;
import ak.dev.nibras.app.chat.realtime.ChatRealtimeBroadcaster;
import ak.dev.nibras.app.chat.realtime.ChatRealtimeEvent;
import ak.dev.nibras.app.chat.realtime.ChatRealtimeEventType;
import ak.dev.nibras.app.chat.repository.ConversationDraftRepository;
import ak.dev.nibras.app.chat.repository.ConversationMemberRepository;
import ak.dev.nibras.app.chat.repository.ConversationRepository;
import ak.dev.nibras.app.chat.repository.HiddenMessageRepository;
import ak.dev.nibras.app.chat.util.DirectKeys;
import ak.dev.nibras.app.chat.util.SnowflakeIdGenerator;
import ak.dev.nibras.app.common.exception.BadRequestException;
import ak.dev.nibras.app.common.exception.ForbiddenException;
import ak.dev.nibras.app.common.exception.ResourceNotFoundException;
import ak.dev.nibras.app.common.messages.ChatMessages;
import ak.dev.nibras.app.common.messages.ModerationMessages;
import ak.dev.nibras.app.chat.util.ChatModeration;
import ak.dev.nibras.app.moderation.enums.ModeratedEntityType;
import ak.dev.nibras.app.moderation.service.ContentModerationService;
import ak.dev.nibras.app.moderation.service.ModerationOutcome;
import ak.dev.nibras.app.moderation.service.ModerationSubmission;
import ak.dev.nibras.app.user.entity.User;
import ak.dev.nibras.app.user.repository.UserRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import java.time.LocalDateTime;
import java.util.*;
import java.util.stream.Collectors;

/**
 * Conversation lifecycle + the caller's per-conversation state: create (DIRECT
 * get-or-create + GROUP), inbox listing, metadata read/update, read-marker,
 * mute/pin/archive, and delete/hide.
 */
@Service
@RequiredArgsConstructor
public class ConversationService {

    private static final int MAX_GROUP_INITIAL_MEMBERS = 256;

    private final ConversationRepository conversationRepo;
    private final ConversationMemberRepository memberRepo;
    private final ConversationDraftRepository draftRepo;
    /** "Delete for me" rows: the list shows a newest message I deleted for myself as deleted (migration 035). */
    private final HiddenMessageRepository hiddenRepo;
    private final ChatConversationFactory conversationFactory;
    private final ChatRelationshipService relationships;
    private final SystemMessageService systemMessages;
    private final ChatNotificationService chatNotifications;
    private final ChatRealtimeBroadcaster broadcaster;
    private final ChatMapper mapper;
    private final UserRepository userRepository;
    private final UnreadBadgeCache unreadBadge;
    private final ChatSettingsService chatSettings;
    /** Automated text moderation of the group's title/description (docs/moderation/). */
    private final ContentModerationService contentModeration;
    // Group chat v2 (docs/chat/CHAT_GROUPS.md)
    private final ak.dev.nibras.app.chat.group.GroupProperties groupProps;
    private final ak.dev.nibras.app.chat.group.GroupStore groupStore;
    private final ak.dev.nibras.app.chat.group.GroupSettingsApplier groupSettingsApplier;

    // ── Create ─────────────────────────────────────────────────────────────────
    // NOTE: the controller calls createDirect / createGroup directly (not a single
    // dispatcher) so that createGroup's @Transactional engages through the Spring
    // proxy — a same-bean dispatch would self-invoke and silently drop the
    // transaction. createDirect is intentionally non-transactional (race-catch).

    /** Race-safe get-or-create for a 1:1 DM. */
    public ConversationResponse createDirect(UUID creatorId, UUID recipientId) {
        if (creatorId.equals(recipientId)) throw new BadRequestException(ChatMessages.SELF_CONVERSATION_MSG);
        userRepository.findById(recipientId)
                .filter(u -> u.getDeletedAt() == null)
                .orElseThrow(() -> new ResourceNotFoundException("User", "id", recipientId));
        if (relationships.isBlockedEitherWay(creatorId, recipientId)) {
            throw new ForbiddenException(
                    ChatMessages.INTERACTION_NOT_ALLOWED_MSG, ChatMessages.BLOCKED);
        }

        String key = DirectKeys.of(creatorId, recipientId);
        Conversation existing = conversationRepo.findByDirectKey(key).orElse(null);
        if (existing != null && existing.getDeletedAt() != null) {
            /* A RETIRED DM: both sides deleted it, the purge job stamped it
               soft-deleted, and its storage may be queued for hard delete. One
               of the pair wants to talk again — revive it. Both members' clear
               floors still hide the old history, so it reopens empty, which is
               exactly what a fresh conversation would show. 0 rows updated
               means the purge's final transaction won the race and the row is
               gone — fall through and create fresh on the freed direct_key. */
            if (conversationRepo.reviveRetiredDirect(existing.getId()) == 0) existing = null;
        }
        UUID convId = existing != null ? existing.getId() : null;
        if (convId == null) {
            try {
                convId = conversationFactory.createDirect(creatorId, recipientId, key);
            } catch (DataIntegrityViolationException race) {
                convId = conversationRepo.findByDirectKey(key)
                        .map(Conversation::getId)
                        .orElseThrow(() -> new BadRequestException(ChatMessages.CONVERSATION_CREATE_FAILED_MSG));
            }
        }
        return get(convId, creatorId);
    }

    @Transactional
    public ConversationResponse createGroup(UUID creatorId, CreateConversationRequest req) {
        if (!StringUtils.hasText(req.getTitle())) {
            throw new BadRequestException(ChatMessages.GROUP_TITLE_REQUIRED_MSG);
        }
        if (groupProps.isEnabled()) {
            if (!ak.dev.nibras.app.chat.group.GroupRules.validName(req.getTitle(), groupProps)) {
                throw new BadRequestException("The group name must be " + groupProps.getNameMin() + " to "
                        + groupProps.getNameMax() + " characters.");
            }
            if (!ak.dev.nibras.app.chat.group.GroupRules.validDescription(req.getDescription(), groupProps)) {
                throw new BadRequestException("The group description can be at most " + groupProps.getDescriptionMax() + " characters.");
            }
            if (groupStore.groupsCreatedSince(creatorId, LocalDateTime.now().minusDays(1)) >= groupProps.getCreatePerDay()) {
                throw new ak.dev.nibras.app.common.exception.ForbiddenException(
                        "You have created too many groups today. Try again tomorrow.", "GROUP_CREATE_LIMIT");
            }
        }
        // De-dupe, drop the creator, drop non-existent / blocked users.
        List<UUID> requested = req.getMemberIds() == null ? List.of() : req.getMemberIds();
        LinkedHashSet<UUID> candidates = new LinkedHashSet<>(requested);
        candidates.remove(creatorId);
        int initialCap = Math.min(MAX_GROUP_INITIAL_MEMBERS, groupProps.getMaxMembers() - 1);
        if (candidates.size() > initialCap) {
            throw new BadRequestException(ChatMessages.GROUP_MAX_INITIAL_MEMBERS_MSG.formatted(initialCap));
        }
        Map<UUID, User> users = candidates.isEmpty() ? Map.of()
                : userRepository.findActiveByIdIn(candidates).stream().collect(Collectors.toMap(User::getId, u -> u));
        // One cached blocked-set lookup instead of a per-candidate block query.
        Set<UUID> blocked = candidates.isEmpty() ? Set.of() : relationships.blockedEitherWayIds(creatorId);
        List<UUID> eligible = candidates.stream()
                .filter(users::containsKey)
                .filter(id -> !blocked.contains(id))
                .toList();
        // Spec §7.4: a person's "who can add me to groups" setting decides whether they are added now or INVITED
        // (accept/decline within 3 days). Someone whose setting blocks it is never silently added.
        List<UUID> toAdd = new ArrayList<>(eligible.size());
        List<UUID> toInvite = new ArrayList<>();
        for (UUID id : eligible) {
            if (!groupProps.isEnabled()) { toAdd.add(id); continue; }
            var pref = ak.dev.nibras.app.chat.group.GroupRules.AddPreference.parse(groupStore.whoCanAddMe(id));
            boolean ok = pref == ak.dev.nibras.app.chat.group.GroupRules.AddPreference.EVERYONE
                    || (pref == ak.dev.nibras.app.chat.group.GroupRules.AddPreference.FRIENDS && relationships.isConnected(creatorId, id));
            (ok ? toAdd : toInvite).add(id);
        }

        Conversation c = conversationRepo.save(Conversation.builder()
                .type(ConversationType.GROUP)
                .title(req.getTitle().trim())
                .description(req.getDescription() == null || req.getDescription().isBlank()
                        ? null : req.getDescription().trim())
                .avatarKey(req.getAvatarKey())
                .ownerId(creatorId)
                .groupSettings(groupProps.isEnabled() && groupProps.isSizeBasedDefaults()
                        ? GroupSettings.defaultsFor(1 + toAdd.size(), groupProps.getSmallGroupMax(),
                                groupProps.getLargeGroupMin(), groupProps.getDefaultHistoryMode())
                        : GroupSettings.defaults())
                .memberCount(1 + toAdd.size())
                .build());

        // Group titles and descriptions are moderated as one unit — a
        // long-lived, widely-rendered piece of text. The id is
        // generated on insert so the row exists first; a rejection throws out of this
        // @Transactional method and takes the insert with it, before any member row
        // or notification exists.
        ModerationOutcome moderation = contentModeration.submitOrThrow(
                ModerationSubmission.of(ModeratedEntityType.CONVERSATION, c.getId().toString(), creatorId)
                        .field("title", c.getTitle())
                        .field("description", c.getDescription()));
        c.setModerationStatus(ChatModeration.marker(moderation));
        conversationRepo.save(c);

        List<ConversationMember> rows = new ArrayList<>(toAdd.size() + 1);
        rows.add(ConversationMember.of(c, creatorId, MemberRole.OWNER));
        for (UUID id : toAdd) rows.add(ConversationMember.of(c, id, MemberRole.MEMBER));
        memberRepo.insertAll(rows);

        String creatorLabel = label(creatorId, users);
        // The GROUP_CREATED system line carries no title, so it is safe to write
        // even while the title is held.
        {
            Map<String, Object> gp = new LinkedHashMap<>();
            gp.put("actor", creatorLabel);
            systemMessages.write(c.getId(), SystemEventType.GROUP_CREATED, creatorId,
                    ak.dev.nibras.app.chat.group.GroupI18n.english("chat.group.created", gp),
                    ak.dev.nibras.app.chat.group.GroupI18n.paramsJson("chat.group.created", gp), null, null);
        }
        for (UUID id : toInvite) {
            if (groupStore.openInvitation(c.getId(), id, creatorId, "INVITE",
                    LocalDateTime.now().plusDays(groupProps.getInvitationExpiryDays()))) {
                chatNotifications.notifyGroupInvitation(id, creatorId, c.getId(), c.getTitle(), creatorLabel, false);
            }
        }

        // Notify + realtime the added members. The invite notification quotes the
        // title into an inbox row and a push payload, which is exactly the kind of
        // one-way delivery a held title must not get; the invite itself still goes
        // out, just without the wording.
        String notifiableTitle = moderation.held() ? null : c.getTitle();
        for (UUID id : toAdd) {
            chatNotifications.notifyAddedToGroup(id, creatorId, c.getId(), notifiableTitle, creatorLabel);
            broadcaster.broadcastTo(id, ChatRealtimeEvent.builder()
                    .eventType(ChatRealtimeEventType.MEMBER_CHANGED)
                    .conversationId(c.getId())
                    .userId(id).memberChange("ADDED").role(MemberRole.MEMBER.name())
                    .build());
        }
        return get(c.getId(), creatorId);
    }

    // ── Read ─────────────────────────────────────────────────────────────────────

    @Transactional(readOnly = true)
    public ConversationResponse get(UUID conversationId, UUID userId) {
        return get(conversationId, userId, true);
    }

    /** {@code perViewer=false} builds the broadcast flavour: the same
     *  actor-perspective DTO minus the cleared-view redaction, for
     *  CONVERSATION_UPDATED payloads that fan out to every member — one
     *  member's clear floor must not blank the row in everyone else's inbox. */
    private ConversationResponse get(UUID conversationId, UUID userId, boolean perViewer) {
        Conversation c = conversationRepo.findById(conversationId)
                .filter(x -> x.getDeletedAt() == null)
                .orElseThrow(() -> new ResourceNotFoundException("Conversation", "id", conversationId));
        ConversationMember me = memberRepo.findMember(conversationId, userId)
                .filter(ConversationMember::canRead)
                .orElseThrow(() -> new ForbiddenException(
                        ChatMessages.NOT_A_MEMBER_MSG, ChatMessages.NOT_A_MEMBER));
        ParticipantSummary peer = null;
        Long peerLastRead = null, peerLastDelivered = null;
        if (c.isDirect()) {
            ConversationMember peerMember = memberRepo.findAllByConversation(conversationId).stream()
                    .filter(m -> !m.getId().getUserId().equals(userId)).findFirst().orElse(null);
            if (peerMember != null) {
                UUID peerId = peerMember.getId().getUserId();
                peer = mapper.toParticipant(userRepository.findById(peerId).orElse(null));
                // Expose the peer's receipt markers only when BOTH share read receipts
                // AND no restrict/pending suppression applies — otherwise a silent
                // restrict (or an unaccepted request) would leak the peer's read/
                // delivered state via this pull path even though the realtime paths
                // suppress it there.
                if (chatSettings.readReceiptsBetween(userId, peerId)
                        && !relationships.suppressEphemeral(conversationId, userId)) {
                    peerLastRead = peerMember.getLastReadMessageId();
                    peerLastDelivered = peerMember.getLastDeliveredMessageId();
                }
            }
        }
        boolean lastHiddenForMe = perViewer && c.getLastMessageId() != null
                && hiddenRepo.existsByUserIdAndMessageId(userId, c.getLastMessageId());
        return mapper.toConversation(c, me, peer, peerLastRead, peerLastDelivered, perViewer, lastHiddenForMe);
    }

    @Transactional(readOnly = true)
    public Page<ConversationResponse> inbox(UUID userId, Pageable pageable) {
        return mapInbox(memberRepo.findInbox(userId, pageable), userId);
    }

    @Transactional(readOnly = true)
    public Page<ConversationResponse> archived(UUID userId, Pageable pageable) {
        return mapInbox(memberRepo.findArchived(userId, pageable), userId);
    }

    private Page<ConversationResponse> mapInbox(Page<ConversationMember> page, UUID userId) {
        List<ConversationMember> members = page.getContent();
        // The conversations of this page, in one round-trip.
        Map<UUID, Conversation> conversations = conversationRepo
                .findAllById(members.stream().map(m -> m.getId().getConversationId()).toList())
                .stream().collect(Collectors.toMap(Conversation::getId, c -> c));
        // Resolve DIRECT peers in one round-trip.
        List<UUID> directConvIds = conversations.values().stream()
                .filter(Conversation::isDirect).map(Conversation::getId).toList();
        Map<UUID, UUID> peerByConv = new HashMap<>();
        if (!directConvIds.isEmpty()) {
            for (ConversationMember peer : memberRepo.findPeers(directConvIds, userId)) {
                peerByConv.putIfAbsent(peer.getId().getConversationId(), peer.getId().getUserId());
            }
        }
        Set<UUID> peerUserIds = new HashSet<>(peerByConv.values());
        Map<UUID, User> users = peerUserIds.isEmpty() ? Map.of()
                : userRepository.findActiveByIdIn(peerUserIds).stream().collect(Collectors.toMap(User::getId, u -> u));
        // Newest messages this user deleted for themselves, in one round-trip: those rows show the message as
        // deleted instead of quoting its text.
        List<Long> newestIds = conversations.values().stream()
                .map(Conversation::getLastMessageId).filter(java.util.Objects::nonNull).toList();
        Set<Long> hiddenNewest = newestIds.isEmpty() ? Set.of()
                : new HashSet<>(hiddenRepo.findHiddenAmong(userId, newestIds));

        return page.map(m -> {
            Conversation c = conversations.get(m.getId().getConversationId());
            ParticipantSummary peer = null;
            if (c.isDirect()) {
                UUID peerId = peerByConv.get(c.getId());
                peer = peerId == null ? null : mapper.toParticipant(users.get(peerId));
            }
            return mapper.toConversation(c, m, peer, null, null, true,
                    c.getLastMessageId() != null && hiddenNewest.contains(c.getLastMessageId()));
        });
    }

    // ── Update ─────────────────────────────────────────────────────────────────────

    @Transactional
    public ConversationResponse update(UUID conversationId, UUID userId, UpdateConversationRequest req) {
        Conversation c = requireGroup(conversationId);
        ConversationMember me = requireActiveMember(conversationId, userId);

        boolean touchedInfo = false;
        if (req.getTitle() != null || req.getAvatarKey() != null || req.getDescription() != null) {
            if (!GroupPermissions.can(me.getRole(), GroupAction.EDIT_INFO, null, c.getGroupSettings())) {
                throw new ForbiddenException(
                        ChatMessages.EDIT_GROUP_INFO_FORBIDDEN_MSG, ChatMessages.ADMINS_ONLY);
            }
            boolean titleChanged = req.getTitle() != null && !req.getTitle().equals(c.getTitle());
            boolean descriptionChanged = req.getDescription() != null
                    && !req.getDescription().equals(c.getDescription());
            if (groupProps.isEnabled()) {
                if (titleChanged && !ak.dev.nibras.app.chat.group.GroupRules.validName(req.getTitle(), groupProps)) {
                    throw new BadRequestException("The group name must be " + groupProps.getNameMin() + " to "
                            + groupProps.getNameMax() + " characters.");
                }
                if (descriptionChanged && !ak.dev.nibras.app.chat.group.GroupRules.validDescription(req.getDescription(), groupProps)) {
                    throw new BadRequestException("The group description can be at most " + groupProps.getDescriptionMax() + " characters.");
                }
            }
            if (titleChanged || descriptionChanged) {
                // §5.5 STRICT, as for group creation: the TITLE_CHANGED system message
                // quotes the new name into every member's timeline the instant it is
                // applied, so an unresolved verdict refuses the change rather than
                // publishing text nobody has cleared.
                requireModeratedInfo(conversationId, userId,
                        titleChanged ? req.getTitle().trim() : c.getTitle(),
                        descriptionChanged
                                ? (req.getDescription().isBlank() ? null : req.getDescription().trim())
                                : c.getDescription());
                c.setModerationStatus(null);
            }
            if (titleChanged) {
                c.setTitle(req.getTitle().trim());
                groupSystem(conversationId, SystemEventType.TITLE_CHANGED, userId, "chat.group.title_changed",
                        Map.of("actor", label(userId, Map.of()), "title", c.getTitle()));
                groupStore.audit(conversationId, userId, "TITLE_CHANGED", null, "{}");
                touchedInfo = true;
            }
            if (descriptionChanged) {
                c.setDescription(req.getDescription().isBlank() ? null : req.getDescription().trim());
                groupSystem(conversationId, SystemEventType.DESCRIPTION_CHANGED, userId, "chat.group.description_changed",
                        Map.of("actor", label(userId, Map.of())));
                groupStore.audit(conversationId, userId, "DESCRIPTION_CHANGED", null, "{}");
                touchedInfo = true;
            }
            if (req.getAvatarKey() != null && !req.getAvatarKey().equals(c.getAvatarKey())) {
                c.setAvatarKey(req.getAvatarKey());
                groupSystem(conversationId, SystemEventType.AVATAR_CHANGED, userId, "chat.group.avatar_changed",
                        Map.of("actor", label(userId, Map.of())));
                groupStore.audit(conversationId, userId, "AVATAR_CHANGED", null, "{}");
                touchedInfo = true;
            }
        }
        if (req.getSettings() != null) {
            if (!GroupPermissions.can(me.getRole(), GroupAction.CHANGE_SETTINGS, null, c.getGroupSettings())) {
                throw new ForbiddenException(
                        ChatMessages.CHANGE_GROUP_SETTINGS_FORBIDDEN_MSG, ChatMessages.ADMINS_ONLY);
            }
            // Validated, MERGED (a stale client that never sends the v2 knobs cannot reset them), audited, announced.
            c.setGroupSettings(groupProps.isEnabled()
                    ? groupSettingsApplier.apply(c, userId, label(userId, Map.of()), req.getSettings())
                    : req.getSettings());
            touchedInfo = true;
        }
        conversationRepo.save(c);

        ConversationResponse resp = get(conversationId, userId);
        if (touchedInfo) {
            // Broadcast flavour, not `resp`: an actor who has cleared this
            // thread would otherwise blank every member's preview (the
            // cleared-view redaction is per-viewer state).
            broadcaster.broadcast(memberRepo.findActiveMemberIds(conversationId),
                    ChatRealtimeEvent.builder()
                            .eventType(ChatRealtimeEventType.CONVERSATION_UPDATED)
                            .conversationId(conversationId)
                            .conversation(get(conversationId, userId, false))
                            .build());
        }
        return resp;
    }

    /** Writes a group SYSTEM message with its English fallback AND the structured i18n key + parameters. */
    private void groupSystem(UUID conversationId, SystemEventType type, UUID actorId, String key, Map<String, ?> params) {
        systemMessages.write(conversationId, type, actorId,
                ak.dev.nibras.app.chat.group.GroupI18n.english(key, params),
                ak.dev.nibras.app.chat.group.GroupI18n.paramsJson(key, params), null, null);
    }

    // ── Read marker ─────────────────────────────────────────────────────────────────

    @Transactional
    public void markRead(UUID conversationId, UUID userId, long lastReadMessageId) {
        ConversationMember me = memberRepo.findMember(conversationId, userId)
                .orElseThrow(() -> new ForbiddenException(
                        ChatMessages.NOT_A_MEMBER_MSG, ChatMessages.NOT_A_MEMBER));
        // One atomic UPDATE of the marker columns only (docs/chat/BRIEF.md §15): forward-only, bounded by the
        // conversation's last message. The old read-then-write of the whole row could undo a concurrent unread
        // bump or a removal, and accepted a marker past the newest message.
        boolean advanced = memberRepo.advanceReadMarker(conversationId, userId, lastReadMessageId) > 0;
        // Opening the chat always clears an explicit "marked unread" flag.
        if (me.isMarkedUnread()) memberRepo.clearMarkedUnread(conversationId, userId);
        unreadBadge.invalidate(userId);
        if (advanced) {
            // Receipts and mention clearing use the stored (bounded) marker, never the raw request.
            lastReadMessageId = memberRepo.findMember(conversationId, userId)
                    .map(ConversationMember::getLastReadMessageId).orElse(lastReadMessageId);
        }
        if (advanced) groupStore.clearMentionsUpTo(conversationId, userId, lastReadMessageId);
        if (!advanced) return;

        // Blue-tick the sender(s) — but never leak receipts on a pending request /
        // restricted thread, or if the reader turned read receipts off (symmetric).
        if (!relationships.suppressEphemeral(conversationId, userId)
                && chatSettings.readReceiptsEnabled(userId)) {
            // Symmetric: only members who ALSO share read receipts get the blue tick,
            // so a peer who turned read receipts off never receives one over SSE.
            List<UUID> recipients = chatSettings.receiptRecipients(
                    memberRepo.findActiveMemberIds(conversationId), userId);
            if (!recipients.isEmpty()) {
                broadcaster.broadcast(recipients, ChatRealtimeEvent.builder()
                        .eventType(ChatRealtimeEventType.RECEIPT_READ)
                        .conversationId(conversationId)
                        .userId(userId).lastReadMessageId(lastReadMessageId)
                        .build());
            }
        }
    }

    /** Mark a chat as unread (WhatsApp/Telegram) — keeps it flagged unread in the
     *  inbox until it is next opened, without touching the read marker. */
    @Transactional
    public void markUnread(UUID conversationId, UUID userId) {
        requireMember(conversationId, userId);
        memberRepo.setMarkedUnread(conversationId, userId, true);
        unreadBadge.invalidate(userId);
    }

    /** Set the disappearing-messages timer (seconds; 0 = off). Group: requires
     *  {@code CHANGE_SETTINGS}; DM: either participant. Writes a system message. */
    @Transactional
    public void setDisappearing(UUID conversationId, UUID userId, int seconds) {
        if (seconds < 0) throw new BadRequestException(ChatMessages.SECONDS_NON_NEGATIVE_MSG);
        Conversation c = conversationRepo.findById(conversationId)
                .filter(x -> x.getDeletedAt() == null)
                .orElseThrow(() -> new ResourceNotFoundException("Conversation", "id", conversationId));
        ConversationMember me = requireActiveMember(conversationId, userId);
        if (c.isGroup()
                && !GroupPermissions.can(me.getRole(), GroupAction.CHANGE_SETTINGS, null, c.getGroupSettings())) {
            throw new ForbiddenException(
                    ChatMessages.CHANGE_GROUP_SETTINGS_FORBIDDEN_MSG, ChatMessages.ADMINS_ONLY);
        }
        // Groups offer the spec's presets only (off / 24 h / 7 d / 90 d); a 1-to-1 keeps its free value.
        if (c.isGroup() && groupProps.isEnabled() && !groupProps.getDisappearingSeconds().contains(seconds)) {
            throw new BadRequestException("Choose off, 24 hours, 7 days or 90 days.");
        }
        c.setDisappearingSeconds(seconds);
        conversationRepo.save(c);
        Map<String, Object> dp = new LinkedHashMap<>();
        dp.put("actor", label(userId, Map.of()));
        if (seconds != 0) dp.put("duration", humanDuration(seconds));
        groupSystem(conversationId, SystemEventType.DISAPPEARING_CHANGED, userId,
                seconds == 0 ? "chat.group.disappearing_off" : "chat.group.disappearing_on", dp);
        if (c.isGroup()) groupStore.audit(conversationId, userId, "DISAPPEARING_CHANGED", null, "{\"seconds\":" + seconds + "}");
        broadcaster.broadcast(memberRepo.findActiveMemberIds(conversationId),
                ChatRealtimeEvent.builder()
                        .eventType(ChatRealtimeEventType.CONVERSATION_UPDATED)
                        // broadcast flavour — see update(): no per-viewer redaction
                        .conversationId(conversationId).conversation(get(conversationId, userId, false))
                        .build());
    }

    private static String humanDuration(int seconds) {
        if (seconds % 86400 == 0) return (seconds / 86400) + "d";
        if (seconds % 3600 == 0) return (seconds / 3600) + "h";
        if (seconds % 60 == 0) return (seconds / 60) + "m";
        return seconds + "s";
    }

    // ── Personal toggles ──────────────────────────────────────────────────────────────

    @Transactional
    public void mute(UUID conversationId, UUID userId, LocalDateTime mutedUntil) {
        ConversationMember me = requireMember(conversationId, userId);
        me.setMutedUntil(mutedUntil);
        memberRepo.update(me);
    }

    @Transactional
    public void pin(UUID conversationId, UUID userId, boolean pinned) {
        ConversationMember me = requireMember(conversationId, userId);
        me.setPinned(pinned);
        memberRepo.update(me);
    }

    @Transactional
    public void archive(UUID conversationId, UUID userId, boolean archived) {
        ConversationMember me = requireMember(conversationId, userId);
        me.setArchived(archived);
        memberRepo.update(me);
    }

    // ── Delete / hide ──────────────────────────────────────────────────────────────────

    /** BF1: optional so tests and slices need not provide it; the lifecycle never throws into this flow. */
    private ak.dev.nibras.app.chat.attachments.ChatMediaLifecycle mediaLifecycle;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setMediaLifecycle(@org.springframework.context.annotation.Lazy ak.dev.nibras.app.chat.attachments.ChatMediaLifecycle mediaLifecycle) {
        this.mediaLifecycle = mediaLifecycle;
    }

    /**
     * {@code DELETE /conversations/{id}}. The <b>group owner</b> deletes the whole
     * group for everyone (destructive soft-delete). <b>Everyone else</b> — a DM participant or a non-owner group member —
     * performs a per-user <b>"delete conversation for me"</b>: the thread is
     * cleared and hidden on their side and re-surfaces (showing only newer
     * messages) the next time the peer sends. See {@link #deleteForMe}.
     */
    @Transactional
    public void delete(UUID conversationId, UUID userId) {
        Conversation c = conversationRepo.findById(conversationId)
                .filter(x -> x.getDeletedAt() == null)
                .orElseThrow(() -> new ResourceNotFoundException("Conversation", "id", conversationId));
        ConversationMember me = requireMember(conversationId, userId);

        if (c.isGroup()
                && GroupPermissions.can(me.getRole(), GroupAction.DELETE_GROUP, null, c.getGroupSettings())) {
            // Owner deletes the group for everyone.
            c.setDeletedAt(LocalDateTime.now());
            conversationRepo.save(c);
            // BF1: every live-location share in it ends now (spec §6.4 "chat deleted" → REVOKED).
            if (mediaLifecycle != null) mediaLifecycle.onConversationDeleted(conversationId);
            broadcaster.broadcast(memberRepo.findActiveMemberIds(conversationId),
                    ChatRealtimeEvent.builder()
                            .eventType(ChatRealtimeEventType.CONVERSATION_UPDATED)
                            .conversationId(conversationId)
                            .memberChange("DELETED")
                            .build());
            return;
        }
        // Everyone else: delete the conversation for me only.
        deleteForMe(c, me);
    }

    /**
     * Clear + hide the conversation for one member: mark everything up to the
     * current last message as cleared, drop it out of BOTH the inbox and the
     * archived list (via {@code deletedAt}), unpin it, and zero the unread state.
     * It re-appears (in the inbox, showing only messages newer than the clear
     * point) when a message with a larger id arrives — the read path floors reads
     * at {@code clearedBeforeMessageId}.
     */
    private void deleteForMe(Conversation c, ConversationMember me) {
        UUID userId = me.getId().getUserId();
        advanceClearFloor(c, me);
        me.setDeletedAt(LocalDateTime.now());   // hidden until something newer arrives
        me.setArchived(false);          // out of the archived list too
        me.setPinned(false);
        // The flag refers to content now below the floor — without this the
        // thread resurrects already wearing an unread dot.
        me.setMarkedUnread(false);
        memberRepo.update(me);
        // A saved draft outlives the row it was written under and would pop back
        // into the composer the moment the thread resurrects — deleting the
        // conversation deletes the half-typed message with it.
        draftRepo.deleteByUserIdAndConversationId(userId, c.getId());
        unreadBadge.invalidate(userId);
        // Sync MY other sessions: nothing else on the wire carries a per-user
        // delete (the peer must see nothing), so without this a second open tab
        // keeps listing the conversation until its next full inbox load. The
        // client already handles memberChange=DELETED by dropping the row.
        broadcaster.broadcastTo(userId, ChatRealtimeEvent.builder()
                .eventType(ChatRealtimeEventType.CONVERSATION_UPDATED)
                .conversationId(c.getId())
                .memberChange("DELETED")
                .build());
    }

    /**
     * {@code POST /conversations/{id}/clear} — per-user "clear chat". Advances the
     * caller's clear floor to the current last message exactly like
     * {@link #deleteForMe}, but leaves the row VISIBLE: the conversation keeps its
     * place in the inbox, empty, and new messages land in it normally. Re-clears
     * are idempotent, and clearing also un-hides a previously deleted-for-me row
     * ({@code deletedAt = null}) — the user is plainly interacting with it again.
     * Only the caller's own membership row is touched; the peer/group is
     * unaffected and never notified.
     */
    @Transactional
    public void clear(UUID conversationId, UUID userId) {
        Conversation c = conversationRepo.findById(conversationId)
                .filter(x -> x.getDeletedAt() == null)
                .orElseThrow(() -> new ResourceNotFoundException("Conversation", "id", conversationId));
        ConversationMember me = requireMember(conversationId, userId);
        advanceClearFloor(c, me);
        me.setDeletedAt(null);
        // The flag refers to content that is now below the floor — without this a
        // marked-unread row keeps its dot over an empty thread.
        me.setMarkedUnread(false);
        memberRepo.update(me);
        unreadBadge.invalidate(userId);
        // Same per-user fan-out rationale as deleteForMe: only MY sessions learn.
        broadcaster.broadcastTo(userId, ChatRealtimeEvent.builder()
                .eventType(ChatRealtimeEventType.CONVERSATION_UPDATED)
                .conversationId(conversationId)
                .memberChange("CLEARED")
                .build());
    }

    /** Shared floor advance for clear / delete-for-me. Deliberately does NOT
     *  advance {@code lastReadMessageId}: clearing is not reading, and the
     *  marker is visible to other people (the group "seen by" set, the DM blue
     *  tick via {@code peerLastRead}) — advancing it here silently confirmed
     *  having read a backlog the user cleared precisely to avoid. The unread
     *  signal is handled instead by the mapper, whose {@code hasUnread} treats
     *  the floor as read ({@code lastMessageId > max(lastRead, clearedBefore)}). */
    private void advanceClearFloor(Conversation c, ConversationMember me) {
        // For an empty conversation (no messages yet) fall back to a "now" floor in
        // Snowflake id-space. Use the LARGEST id of the current millisecond (all 22
        // node+seq bits set) so any strictly-later message re-surfaces the thread —
        // the smallest-id form could collide with a same-ms node-0/seq-0 message id
        // and leave the conversation stuck invisible.
        long highWater = c.getLastMessageId() != null
                ? c.getLastMessageId()
                : (((System.currentTimeMillis() - SnowflakeIdGenerator.CUSTOM_EPOCH) << 22) | ((1L << 22) - 1));
        me.setClearedBeforeMessageId(highWater);
        me.setUnreadCount(0);
    }

    // ── helpers ──────────────────────────────────────────────────────────────────────

    /**
     * Scores a proposed group title/description and refuses the edit unless it
     * clears outright. Only the caller's own transaction is rolled back — the case
     * row survives in its REQUIRES_NEW transaction, so the refusal stays
     * explainable.
     */
    private void requireModeratedInfo(UUID conversationId, UUID actorId,
                                      String title, String description) {
        ModerationOutcome moderation = contentModeration.submit(
                ModerationSubmission.of(ModeratedEntityType.CONVERSATION,
                                conversationId.toString(), actorId)
                        .field("title", title)
                        .field("description", description));
        if (moderation.rejected()) {
            throw new BadRequestException(ModerationMessages.CONTENT_REJECTED_MSG,
                    ModerationMessages.CONTENT_REJECTED);
        }
        if (moderation.held()) {
            throw new BadRequestException(ModerationMessages.CONTENT_UNDER_REVIEW_MSG,
                    ModerationMessages.CONTENT_UNDER_REVIEW);
        }
    }

    private Conversation requireGroup(UUID conversationId) {
        Conversation c = conversationRepo.findById(conversationId)
                .filter(x -> x.getDeletedAt() == null)
                .orElseThrow(() -> new ResourceNotFoundException("Conversation", "id", conversationId));
        if (!c.isGroup()) throw new BadRequestException(ChatMessages.GROUP_ONLY_ACTION_MSG);
        return c;
    }

    private ConversationMember requireMember(UUID conversationId, UUID userId) {
        return memberRepo.findMember(conversationId, userId)
                .orElseThrow(() -> new ForbiddenException(
                        ChatMessages.NOT_A_MEMBER_MSG, ChatMessages.NOT_A_MEMBER));
    }

    private ConversationMember requireActiveMember(UUID conversationId, UUID userId) {
        return memberRepo.findMember(conversationId, userId)
                .filter(ConversationMember::isActive)
                .orElseThrow(() -> new ForbiddenException(
                        ChatMessages.NOT_AN_ACTIVE_MEMBER_MSG, ChatMessages.NOT_A_MEMBER));
    }

    private String label(UUID userId, Map<UUID, User> known) {
        User u = known.get(userId);
        if (u == null) u = userRepository.findById(userId).orElse(null);
        return u != null ? "@" + u.getUsername() : "Someone";
    }
}
