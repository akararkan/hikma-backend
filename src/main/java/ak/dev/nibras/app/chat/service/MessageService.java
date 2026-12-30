package ak.dev.nibras.app.chat.service;

import ak.dev.nibras.app.chat.cassandra.entity.MediaRef;
import ak.dev.nibras.app.chat.cassandra.entity.MessageByConversationEntity;
import ak.dev.nibras.app.chat.cassandra.entity.MessageByIdEntity;
import ak.dev.nibras.app.chat.cassandra.repository.MessageByConversationRepository;
import ak.dev.nibras.app.chat.cassandra.repository.MessageByIdRepository;
import ak.dev.nibras.app.chat.dto.request.ContactDto;
import ak.dev.nibras.app.chat.dto.request.LocationDto;
import ak.dev.nibras.app.chat.dto.request.MediaRefDto;
import ak.dev.nibras.app.chat.dto.request.PollCreateDto;
import ak.dev.nibras.app.chat.dto.request.SendMessageRequest;
import ak.dev.nibras.app.chat.dto.response.MessageResponse;
import ak.dev.nibras.app.chat.dto.response.ReactionSummary;
import ak.dev.nibras.app.chat.dto.response.ReplyPreview;
import ak.dev.nibras.app.chat.entity.Conversation;
import ak.dev.nibras.app.chat.entity.ConversationMember;
import ak.dev.nibras.app.chat.entity.MessageRequest;
import ak.dev.nibras.app.chat.enums.*;
import ak.dev.nibras.app.chat.mapper.ChatMapper;
import ak.dev.nibras.app.chat.permission.ChatPermissionEngine;
import ak.dev.nibras.app.chat.permission.ChatRelationshipService;
import ak.dev.nibras.app.chat.permission.GroupPermissions;
import ak.dev.nibras.app.chat.realtime.ChatRealtimeBroadcaster;
import ak.dev.nibras.app.chat.realtime.ChatRealtimeEvent;
import ak.dev.nibras.app.chat.realtime.ChatRealtimeEventType;
import ak.dev.nibras.app.chat.entity.ConversationPin;
import ak.dev.nibras.app.chat.repository.ConversationMemberRepository;
import ak.dev.nibras.app.chat.repository.ConversationPinRepository;
import ak.dev.nibras.app.chat.repository.ConversationRepository;
import ak.dev.nibras.app.chat.repository.MessageRequestRepository;
import ak.dev.nibras.app.chat.search.service.ChatSearchService;
import ak.dev.nibras.app.chat.util.ChatBuckets;
import ak.dev.nibras.app.chat.util.ChatModeration;
import ak.dev.nibras.app.chat.util.MessageLinks;
import ak.dev.nibras.app.chat.util.SnowflakeIdGenerator;
import ak.dev.nibras.app.moderation.enums.ModeratedEntityType;
import ak.dev.nibras.app.moderation.service.ContentModerationService;
import ak.dev.nibras.app.moderation.service.ModerationOutcome;
import ak.dev.nibras.app.moderation.service.ModerationSubmission;
import ak.dev.nibras.app.common.exception.BadRequestException;
import ak.dev.nibras.app.common.exception.ForbiddenException;
import ak.dev.nibras.app.common.exception.ResourceNotFoundException;
import ak.dev.nibras.app.common.messages.ChatMessages;
import ak.dev.nibras.app.common.cache.RateLimiter;
import ak.dev.nibras.app.common.util.MentionExtractor;
import ak.dev.nibras.app.research.service.S3StorageService;
import ak.dev.nibras.app.user.entity.User;
import ak.dev.nibras.app.user.repository.UserRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.*;
import java.util.stream.Collectors;

/**
 * The message hot path: send (idempotent, permission-gated, single-partition
 * Cassandra write + a couple of indexed Postgres updates + non-blocking realtime
 * publish), plus edit, soft-delete, reactions, forward, and delivered receipts.
 * No scan, no join, no lock on the write path.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class MessageService {

    /** Eager per-member unread fan-out is fine up to here; above it we go lazy. */
    private static final int LARGE_GROUP_CUTOFF = 256;
    /** Messages a stranger may send into an unaccepted thread before it's blocked. */
    private static final int STRANGER_MESSAGE_CAP = 3;

    private final SnowflakeIdGenerator snowflake;
    private final MessageByConversationRepository messageRepo;
    private final MessageByIdRepository messageByIdRepo;
    private final ak.dev.nibras.app.media.service.MediaIngestService mediaIngest;
    private final ConversationRepository conversationRepo;
    private final ConversationMemberRepository memberRepo;
    private final MessageRequestRepository messageRequestRepo;
    private final ChatPermissionEngine permissionEngine;
    private final ChatRelationshipService relationships;
    private final ChatIdempotencyService idempotency;
    private final ReactionService reactionService;
    private final ChatRealtimeBroadcaster broadcaster;
    private final ChatNotificationService chatNotifications;
    private final PresenceService presence;
    private final UnreadBadgeCache unreadBadge;
    private final ChatMapper mapper;
    private final UserRepository userRepository;
    private final S3StorageService storageService;
    private final RateLimiter rateLimiter;
    private final ConversationPinRepository pinRepo;
    private final SystemMessageService systemMessages;
    private final ChatSearchService chatSearch;
    private final ak.dev.nibras.app.chat.repository.HiddenMessageRepository hiddenRepo;
    private final ak.dev.nibras.app.chat.repository.MessageStarRepository starRepo;
    private final ChatSettingsService chatSettings;
    private final org.springframework.data.cassandra.core.CassandraOperations cassandraOps;
    private final PollService pollService;
    /** CH1: attachments / voice / location seam (docs/chat/CHAT_MEDIA_LOCATION.md). No-ops when every flag is off. */
    private final ak.dev.nibras.app.chat.attachments.ChatMediaHooks mediaHooks;
    /** Feed ranking: counts a shared post or reel (optional: absent in slices that do not load the feed). */
    private ak.dev.nibras.app.feed.social.ShareSignalService shareSignals;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setShareSignals(@org.springframework.context.annotation.Lazy ak.dev.nibras.app.feed.social.ShareSignalService shareSignals) { this.shareSignals = shareSignals; }

    /** SHARE cards: validates a reference on send (the sender must be able to see and share the item). */
    private final ak.dev.nibras.app.sharing.ShareCardService shareCards;
    private final ak.dev.nibras.app.chat.cassandra.repository.MediaByConversationRepository mediaGalleryRepo;
    private final ak.dev.nibras.app.chat.repository.ConversationDraftRepository draftRepo;
    private final com.fasterxml.jackson.databind.ObjectMapper objectMapper;
    /** Automated text moderation (docs/moderation/) — every user-authored message
     *  body, poll, location label and contact name passes through it before the
     *  Cassandra write. */
    private final ContentModerationService contentModeration;
    // Group chat v2 (docs/chat/CHAT_GROUPS.md)
    private final ak.dev.nibras.app.chat.group.GroupProperties groupProps;
    private final ak.dev.nibras.app.chat.group.GroupSendPolicy groupSendPolicy;
    private final ak.dev.nibras.app.chat.group.GroupStore groupStore;
    private final ak.dev.nibras.app.chat.group.GroupFanoutService groupFanout;
    private final ak.dev.nibras.app.chat.group.ExpiringFilesService expiringFiles;
    private final ak.dev.nibras.app.chat.group.MessageInfoService messageInfo;
    /** Per-conversation numbers + durable idempotency (change set 034, docs/chat/BRIEF.md §15). */
    private final ak.dev.nibras.app.chat.seq.ChatSeqStore seqStore;

    // ── SEND ──────────────────────────────────────────────────────────────────

    @Transactional
    public MessageResponse send(UUID conversationId, UUID senderId, SendMessageRequest req) {
        rateLimiter.check("chat-send", senderId, 30, Duration.ofSeconds(10));

        Conversation convo = conversationRepo.findById(conversationId)
                .filter(c -> c.getDeletedAt() == null)
                .orElseThrow(() -> new ResourceNotFoundException("Conversation", "id", conversationId));

        ConversationMember senderMember = memberRepo.findMember(conversationId, senderId)
                .orElseThrow(() -> new ForbiddenException(
                        ChatMessages.NOT_A_MEMBER_MSG, ChatMessages.NOT_A_MEMBER));

        // Idempotency: mint the id, then claim the nonce. A retry that lost the
        // race returns the already-created message instead of a second row.
        long messageId = snowflake.nextId();
        if (!idempotency.claim(senderId, req.getClientNonce(), messageId)) {
            Long existing = idempotency.existingMessageId(senderId, req.getClientNonce());
            if (existing != null) return echoExisting(existing, senderId, conversationId, req);
        }

        try {
            // Durable idempotency: the same (conversation, sender, client id) is the same message, even after the
            // Redis key expired or Redis was down. Written before the message, in this transaction.
            Long earlier = seqStore.claimClientId(conversationId, senderId, req.getClientNonce(), messageId);
            if (earlier != null) {
                idempotency.release(senderId, req.getClientNonce());
                return echoExisting(earlier, senderId, conversationId, req);
            }

            // Permission — group vs direct.
            SendDecision decision = SendDecision.ALLOW;
            UUID directPeer = null;
            if (convo.isGroup()) {
                authorizeGroupSend(senderMember, convo);
                // v2 rules: media / links / polls / newcomer limit / @everyone (server-side, never trusts the client).
                groupSendPolicy.authorize(convo, senderMember,
                        req.getType() == null ? "TEXT" : req.getType().name(), req.getBody(), req.getPoll() != null);
            } else if (convo.isSaved()) {
                // BF1: saved messages — only the owner ever writes here; nobody else is ever delivered to.
                if (!senderId.equals(convo.getOwnerId())) {
                    throw new ForbiddenException(ChatMessages.NOT_A_MEMBER_MSG, ChatMessages.NOT_A_MEMBER);
                }
            } else {
                directPeer = otherDirectMember(conversationId, senderId);
                decision = permissionEngine.authorizeDirectSend(senderId, directPeer);
                if (decision == SendDecision.DENY) {
                    throw new ForbiddenException(
                            ChatMessages.INTERACTION_NOT_ALLOWED_MSG, ChatMessages.BLOCKED);
                }
            }

            // Stranger first contact → ensure request row + enforce the pre-accept cap.
            boolean requestJustCreated = false;
            MessageRequest request = null;
            if (decision == SendDecision.ROUTE_TO_REQUEST) {
                RequestOutcome ro = ensureRequestAndCap(convo, senderId, directPeer, messageId);
                request = ro.request();
                requestJustCreated = ro.justCreated();
            }

            // Poll payload — POLL messages must carry one, others must not.
            String pollJson = null;
            if (req.getPoll() != null) {
                if (req.getType() != null && req.getType() != MessageType.POLL) {
                    throw new BadRequestException(ChatMessages.POLL_PAYLOAD_TYPE_MISMATCH_MSG);
                }
                req.setType(MessageType.POLL);
                pollJson = pollService.validateAndSerialize(req.getPoll());
            } else if (req.getType() == MessageType.POLL) {
                throw new BadRequestException(ChatMessages.POLL_PAYLOAD_REQUIRED_MSG);
            }

            // CH1: attachment ids are validated, linked and turned into refs; raw refs follow the legacy-refs
            // policy; a static pin is normalised and a live handle may only come from LiveLocationService.
            ak.dev.nibras.app.chat.attachments.ChatMediaHooks.Prepared prepared =
                    mediaHooks.prepare(senderId, conversationId, req, messageId, convo.getDisappearingSeconds());
            if (prepared.typeOverride() != null) req.setType(prepared.typeOverride());
            req.setLocation(mediaHooks.prepareLocation(req.getType(), req.getLocation()));

            // Location / contact payloads — required by their types, forbidden otherwise.
            String locationJson = payloadJson(
                    req.getType() == MessageType.LOCATION || req.getType() == MessageType.LIVE_LOCATION,
                    req.getLocation(), "LOCATION", "location");
            String contactJson = payloadJson(req.getType() == MessageType.CONTACT,
                    req.getContact(), "CONTACT", "contact");

            String shareJson = null;
            if (req.getType() == MessageType.SHARE) {
                shareJson = shareCards.validatedReferenceJson(senderId, req.getShare());
            } else if (req.getShare() != null) {
                throw new BadRequestException(ChatMessages.SHARE_PAYLOAD_TYPE_MISMATCH_MSG);
            }

            String type = req.getType() != null ? req.getType().name() : MessageType.TEXT.name();
            List<MediaRef> media = prepared.usesAttachments() ? prepared.refs() : buildMedia(req.getMedia());
            Set<UUID> mentions = resolveMentions(req.getBody());

            // Automated moderation runs BEFORE the Cassandra write, so a blocked
            // message leaves no row anywhere — the same contract createPost has.
            // It is placed after the permission gates: there is no point scoring
            // text from someone who was never allowed to send it.
            ModerationOutcome moderation = contentModeration.submitOrThrow(
                    submissionFor(messageId, senderId, convo, req.getBody(),
                            req.getPoll(), req.getLocation(), req.getContact()));

            MessageResponse response = persist(convo, senderId, messageId, type,
                    req.getBody(), media, mentions, req.getReplyToId(), null, pollJson,
                    locationJson, contactJson, shareJson, moderation);

            // Sending clears the user's draft for this conversation (Telegram).
            try { draftRepo.deleteByUserIdAndConversationId(senderId, conversationId); }
            catch (Exception ignored) { /* best-effort */ }

            if (moderation.held()) {
                // Everything below publishes the text — dispatch delivers the body to every
                // member and fires bells. ChatMessageModerationApplier runs the same
                // block if and when the verdict clears.
                log.debug("[CHAT] message {} held for moderation ({}), delivery deferred",
                        messageId, moderation.status());
                return response;
            }

            // Visible now, so it takes the conversation's next number (a held message is numbered on release).
            response = response.withSeq(seqStore.assign(conversationId, messageId));

            // Redact the notification/inbox preview for disappearing conversations so
            // the body doesn't linger in a push notification either.
            // a limited text never rides in an inbox row, a notification or a push: the generic wording is used (text moderation v2)
            String preview = convo.getDisappearingSeconds() > 0 || moderation.limited()
                    ? disappearingPreview(type, media)
                    : previewOf(req.getBody(), type, media);
            dispatch(convo, senderId, directPeer, decision, request, requestJustCreated,
                    response, preview, req.isSilent());

            // a post or reel sent in a chat is a share signal for the feed (once per person, post and day; best effort)
            if (shareSignals != null && req.getType() == MessageType.SHARE && req.getShare() != null) {
                try { shareSignals.messageShared(senderId, req.getShare().getContentType(), req.getShare().getContentId()); }
                catch (RuntimeException ignored) { /* never fails the send */ }
            }

            return response;
        } catch (RuntimeException e) {
            // Freed so a legitimate retry re-attempts rather than echoing a message
            // that was never written (send rejected before persistence).
            //
            // A moderation rejection deliberately takes this same path. Holding the
            // nonce would be worse than useless: the retry would resolve it to the
            // claimed id, find no row behind it, and echoExisting would synthesise a
            // success response for a message that does not exist — the client would
            // believe a blocked message had been delivered. Re-scoring the retry
            // costs one inference call, and chat-send rate limiting already bounds
            // how often that can happen.
            mediaHooks.unlink(messageId);
            idempotency.release(senderId, req.getClientNonce());
            throw e;
        }
    }

    // ── FORWARD ─────────────────────────────────────────────────────────────────

    @Transactional
    public MessageResponse forward(long sourceMessageId, UUID senderId, UUID targetConversationId, String nonce) {
        MessageByIdEntity src = messageByIdRepo.findById(sourceMessageId)
                .filter(m -> !Boolean.TRUE.equals(m.getDeleted()))
                .orElseThrow(() -> new ResourceNotFoundException("Message", "id", sourceMessageId));
        mediaHooks.assertForwardable(src);   // CH1: a live location can never be forwarded

        // Must be able to read the source.
        ConversationMember srcMember = memberRepo.findMember(src.getConversationId(), senderId)
                .filter(ConversationMember::canRead)
                .orElseThrow(() -> new ForbiddenException(
                        ChatMessages.SOURCE_MESSAGE_INACCESSIBLE_MSG, ChatMessages.NOT_A_MEMBER));

        Conversation source = conversationRepo.findById(src.getConversationId()).orElse(null);

        /* …and must be able to read THIS message. Every read path floors at the
           caller's clear point / hidden-history join point / per-message hide /
           moderation hold (MessageQueryService), and a forward is a read that
           re-publishes — without the identical gates, any message id below the
           caller's floor was exfiltratable by forwarding it into their own DM.
           404, not 403: same answer getOne gives, and a distinct status would
           itself confirm the message exists. */
        Long srcFloor = source == null ? null : MessageQueryService.floorMessageId(source, srcMember);
        if ((srcFloor != null && sourceMessageId < srcFloor)
                || hiddenRepo.existsByUserIdAndMessageId(senderId, sourceMessageId)
                || ChatModeration.hiddenFrom(src.getModerationStatus(), src.getSenderId(), senderId)) {
            throw new ResourceNotFoundException("Message", "id", sourceMessageId);
        }

        Conversation target = conversationRepo.findById(targetConversationId)
                .filter(c -> c.getDeletedAt() == null)
                .orElseThrow(() -> new ResourceNotFoundException("Conversation", "id", targetConversationId));
        ConversationMember targetMember = memberRepo.findMember(targetConversationId, senderId)
                .orElseThrow(() -> new ForbiddenException(
                        ChatMessages.NOT_TARGET_MEMBER_MSG, ChatMessages.NOT_A_MEMBER));

        SendDecision decision = SendDecision.ALLOW;
        UUID directPeer = null;
        if (target.isGroup()) {
            authorizeGroupSend(targetMember, target);
            groupSendPolicy.authorize(target, targetMember, src.getType(), src.getBody(), false);
        } else if (target.isSaved()) {
            // BF1: forwarding into your own saved messages.
            if (!senderId.equals(target.getOwnerId())) {
                throw new ForbiddenException(ChatMessages.NOT_TARGET_MEMBER_MSG, ChatMessages.NOT_A_MEMBER);
            }
        } else {
            directPeer = otherDirectMember(targetConversationId, senderId);
            decision = permissionEngine.authorizeDirectSend(senderId, directPeer);
            if (decision == SendDecision.DENY) {
                throw new ForbiddenException(
                        ChatMessages.INTERACTION_NOT_ALLOWED_MSG, ChatMessages.BLOCKED);
            }
        }

        long messageId = snowflake.nextId();
        if (!idempotency.claim(senderId, nonce, messageId)) {
            Long existing = idempotency.existingMessageId(senderId, nonce);
            if (existing != null) return mapById(existing, senderId);
        }

        try {
            boolean requestJustCreated = false;
            MessageRequest request = null;
            if (decision == SendDecision.ROUTE_TO_REQUEST) {
                RequestOutcome ro = ensureRequestAndCap(target, senderId, directPeer, messageId);
                request = ro.request();
                requestJustCreated = ro.justCreated();
            }

            // A forward re-publishes the text to a new audience, so it is scored as
            // its own unit against the new message id — the source's verdict was
            // reached in a different conversation and does not carry over.
            ModerationOutcome moderation = contentModeration.submitOrThrow(
                    ModerationSubmission.of(ModeratedEntityType.CHAT_MESSAGE,
                                    Long.toString(messageId), senderId)
                            .parent(targetConversationId.toString())
                            .field("body", src.getBody()));

            MessageResponse response = persist(target, senderId, messageId, src.getType(),
                    src.getBody(), src.getMedia(), null, null, src.getConversationId(),
                    src.getPoll(), // forwarded poll keeps the definition; votes start fresh
                    src.getLocation(), src.getContact(), src.getShare(), moderation);
            mediaHooks.onForward(src, messageId, senderId, targetConversationId, target.getDisappearingSeconds());

            if (moderation.held()) {
                log.debug("[CHAT] forward {} held for moderation ({}), delivery deferred",
                        messageId, moderation.status());
                return response;
            }

            response = response.withSeq(seqStore.assign(targetConversationId, messageId));

            String preview = target.getDisappearingSeconds() > 0 || moderation.limited()
                    ? disappearingPreview(src.getType(), src.getMedia())
                    : previewOf(src.getBody(), src.getType(), src.getMedia());
            dispatch(target, senderId, directPeer, decision, request, requestJustCreated,
                    response, preview, false);
            messageInfo.recordForward(sourceMessageId);   // "forwarded many times" marker (docs/chat/CHAT_GROUPS.md)
            return response;
        } catch (RuntimeException e) {
            idempotency.release(senderId, nonce);
            throw e;
        }
    }

    // ── EDIT ─────────────────────────────────────────────────────────────────────

    @Transactional
    public MessageResponse edit(long messageId, UUID userId, String body) {
        MessageByIdEntity m = messageByIdRepo.findById(messageId)
                .orElseThrow(() -> new ResourceNotFoundException("Message", "id", messageId));
        /* A soft-deleted conversation (owner-deleted, or retired for purge)
           takes no writes of ANY kind. The own-sender branch below never loads
           the conversation, so without this gate an edit could write into a
           retired thread for its whole grace window — and racing the purge,
           re-create cells in partitions being irreversibly deleted. */
        requireLiveConversation(m.getConversationId());
        if (Boolean.TRUE.equals(m.getDeleted())) {
            throw new BadRequestException(ChatMessages.EDIT_DELETED_MESSAGE_MSG);
        }
        if (MessageType.SYSTEM.name().equals(m.getType())) {
            throw new BadRequestException(ChatMessages.EDIT_SYSTEM_MESSAGE_MSG);
        }
        if (!userId.equals(m.getSenderId())) {
            throw new ForbiddenException(
                    ChatMessages.EDIT_OWN_MESSAGES_ONLY_MSG, ChatMessages.ACCESS_FORBIDDEN);
        }
        if (groupProps.isEnabled() && !ak.dev.nibras.app.chat.group.GroupRules.withinEditWindow(
                m.getCreatedAt(), Instant.now(), groupProps.getEditWindowMinutes())) {
            throw new ForbiddenException("Messages can only be edited for " + groupProps.getEditWindowMinutes()
                    + " minutes after they are sent.", "EDIT_WINDOW_EXPIRED");
        }
        // §5.5 — an edit re-enters moderation. Without this, blocked text could be
        // laundered in by sending something benign and immediately PATCHing it.
        // Scored before the write, so a rejection leaves the old body in place.
        ModerationOutcome moderation = contentModeration.submitOrThrow(
                ModerationSubmission.of(ModeratedEntityType.CHAT_MESSAGE,
                                Long.toString(messageId), m.getSenderId())
                        .parent(m.getConversationId().toString())
                        .field("body", body));

        Instant now = Instant.now();
        // Preserve the disappearing guarantee: an edit must NOT resurrect a TTL'd
        // message. Re-apply the remaining TTL so the edited body expires with the rest
        // of the row (a plain UPDATE writes body with no TTL = forever).
        int ttl = remainingDisappearingTtl(m.getConversationId(), m.getCreatedAt(), now);
        if (ttl > 0) {
            messageRepo.editBodyWithTtl(m.getConversationId(), m.getBucket(), messageId, body, now, ttl);
            messageByIdRepo.editBodyWithTtl(messageId, body, now, ttl);
        } else {
            messageRepo.editBody(m.getConversationId(), m.getBucket(), messageId, body, now);
            messageByIdRepo.editBody(messageId, body, now);
        }
        m.setBody(body);
        m.setEditedAt(now);
        // Text moderation v2: the flag follows the edited text (set when limited now, cleared when it no longer is). A disappearing message is
        // written USING TTL so the cell expires with the row.
        applyLimited(m, moderation.limited(), ttl);
        // Cassandra keeps exactly one revision of the body, so a borderline edit
        // cannot keep serving the previously approved wording — the roadmap's
        // "strict" option has nothing to serve. The edit is applied and the message
        // drops back into the held state (APPROVED → IN_REVIEW of §5.1): everyone
        // but its sender sees it blank until the verdict lands.
        String marker = ChatModeration.marker(moderation);
        boolean held = moderation.held();
        if (held || ChatModeration.held(m.getModerationStatus())) {
            messageRepo.setModerationStatus(m.getConversationId(), m.getBucket(), messageId, marker);
            messageByIdRepo.setModerationStatus(messageId, marker);
            m.setModerationStatus(marker);
        }

        if (ttl <= 0 && !held && !moderation.limited()) chatSearch.indexAsync(m); // never index a disappearing, held or limited body
        if (moderation.limited() && !held) chatSearch.deleteAsync(messageId);
        if (held) {
            // The edited body must not be pushed to anyone yet, but live clients are
            // still holding the previous text that no longer exists anywhere — so
            // they are told the message is now blank rather than left showing it.
            chatSearch.deleteAsync(messageId);
            // The inbox preview still holds the previous text: swap in the non-revealing placeholder a held send gets.
            conversationRepo.refreshLastMessagePreview(m.getConversationId(), messageId,
                    disappearingPreview(m.getType(), m.getMedia()));
            broadcastEdit(m.getConversationId(), messageId, null, now);
            log.debug("[CHAT] edit of {} held for moderation ({})", messageId, moderation.status());
            return mapById(messageId, userId);
        }

        // A message that was held at send has never been fanned out, so an edit
        // that finally clears it is its FIRST delivery, not an edit broadcast.
        // Sending only MESSAGE_EDITED here would leave it readable on refresh but
        // never actually delivered: no bell, no inbox preview.
        if (Boolean.FALSE.equals(m.getDelivered())) {
            publishModeratedMessage(messageId);
            return mapById(messageId, userId);
        }

        // The conversation list reads last_message_preview as stored, so an edit of the newest message must rewrite
        // it (the repository guard makes this a no-op once a newer message owns the pointer). A disappearing
        // conversation keeps its placeholder: the body never goes to Postgres.
        if (ttl <= 0) {
            conversationRepo.refreshLastMessagePreview(m.getConversationId(), messageId,
                    moderation.limited() ? disappearingPreview(m.getType(), m.getMedia()) : previewOf(body, m.getType(), m.getMedia()));
        }
        broadcastEdit(m.getConversationId(), messageId, body, now);
        return mapById(messageId, userId);
    }

    private void broadcastEdit(UUID conversationId, long messageId, String body, Instant editedAt) {
        broadcaster.broadcast(memberRepo.findReadableMemberIds(conversationId),
                ChatRealtimeEvent.builder()
                        .eventType(ChatRealtimeEventType.MESSAGE_EDITED)
                        .conversationId(conversationId)
                        .messageId(messageId).body(body).editedAt(editedAt)
                        .build());
    }

    // ── DELETE (soft) ─────────────────────────────────────────────────────────────

    /** Inbox preview of a message deleted for everyone — the text the app shows on MESSAGE_DELETED. */
    static final String DELETED_PREVIEW = "Message deleted";

    @Transactional
    public void delete(long messageId, UUID userId) {
        MessageByIdEntity m = messageByIdRepo.findById(messageId)
                .orElseThrow(() -> new ResourceNotFoundException("Message", "id", messageId));
        if (Boolean.TRUE.equals(m.getDeleted())) return; // idempotent

        Conversation convo = conversationRepo.findById(m.getConversationId()).orElse(null);
        boolean own = userId.equals(m.getSenderId());
        boolean removedByAdmin = false;
        if (own && groupProps.isEnabled() && !ak.dev.nibras.app.chat.group.GroupRules.withinDeleteWindow(
                m.getCreatedAt(), Instant.now(), groupProps.getDeleteForEveryoneHours())) {
            throw new ForbiddenException("You can delete a message for everyone only within "
                    + groupProps.getDeleteForEveryoneHours() + " hours. You can still delete it for yourself.",
                    "DELETE_WINDOW_EXPIRED");
        }
        if (!own) {
            // Group admins/owners may delete anyone's message.
            ConversationMember me = memberRepo.findMember(m.getConversationId(), userId).orElse(null);
            boolean adminDelete = convo != null && convo.isGroup() && me != null && me.isActive()
                    && GroupPermissions.can(me.getRole(), GroupAction.DELETE_ANY_MESSAGE, null, convo.getGroupSettings());
            if (!adminDelete) {
                throw new ForbiddenException(
                        ChatMessages.DELETE_MESSAGE_FORBIDDEN_MSG, ChatMessages.ACCESS_FORBIDDEN);
            }
            removedByAdmin = true;
        }
        if (removedByAdmin) {
            // The placeholder says WHO removed it ("Removed by an admin"): systemEvent = REMOVED_BY_ADMIN on the tombstone.
            messageRepo.tombstoneRemovedByAdmin(m.getConversationId(), m.getBucket(), messageId);
            messageByIdRepo.tombstoneRemovedByAdmin(messageId);
            groupStore.audit(m.getConversationId(), userId, "MESSAGE_REMOVED_BY_ADMIN", m.getSenderId(), "{}");   // never content
        } else {
            messageRepo.tombstone(m.getConversationId(), m.getBucket(), messageId);
            messageByIdRepo.tombstone(messageId);
        }
        expiringFiles.forget(messageId);
        reactionService.clear(messageId);
        chatSearch.deleteAsync(messageId);
        pinRepo.deletePin(m.getConversationId(), messageId); // a deleted message can't stay pinned
        starRepo.deleteByMessageId(messageId);   // documented: a deleted message drops its stars
        hiddenRepo.deleteByMessageId(messageId); // and its per-user "delete for me" rows
        if (StringUtils.hasText(m.getPoll())) pollService.clear(messageId); // poll votes + counts
        dropGalleryRows(m);                      // shared-media gallery index rows
        mediaHooks.onMessageDeleted(messageId);  // CH1: stored files go after the safety delay; a live share ends
        dropStoredMedia(m);                      // R2 objects (asset-aware, forwards excluded)
        // Delete for everyone: the stored inbox preview must not keep showing the deleted text after a reload. Same
        // text the app writes live on MESSAGE_DELETED; only while this message is still the conversation's newest.
        // The list keeps the deleted message as the newest one and flags it, so the app can say "This message was
        // deleted" / "You deleted this message" instead of quoting an older message or the deleted text.
        conversationRepo.markLastMessageDeleted(m.getConversationId(), messageId, DELETED_PREVIEW);

        List<UUID> recipients = memberRepo.findReadableMemberIds(m.getConversationId());
        broadcaster.broadcast(recipients, ChatRealtimeEvent.builder()
                .eventType(ChatRealtimeEventType.MESSAGE_DELETED)
                .conversationId(m.getConversationId())
                .messageId(messageId)
                .build());
    }

    // ── REACTIONS ──────────────────────────────────────────────────────────────────

    @Transactional
    public List<ReactionSummary> react(long messageId, UUID userId, String emoji) {
        MessageByIdEntity m = requirePostableMessage(messageId, userId);
        boolean changed = reactionService.react(messageId, userId, emoji);
        if (changed) {
            broadcastReaction(m.getConversationId(), messageId, userId, emoji, true);
        }
        return reactionService.detailFor(messageId, userId);
    }

    @Transactional
    public List<ReactionSummary> unreact(long messageId, UUID userId) {
        MessageByIdEntity m = requirePostableMessage(messageId, userId);
        String removed = reactionService.unreact(messageId, userId);
        if (removed != null) {
            broadcastReaction(m.getConversationId(), messageId, userId, removed, false);
        }
        return reactionService.detailFor(messageId, userId);
    }

    // ── DELIVERED RECEIPT ────────────────────────────────────────────────────────────

    @Transactional
    public void markDelivered(long messageId, UUID userId) {
        MessageByIdEntity m = requireReadableMessage(messageId, userId);
        // Persist the delivered high-water so the DM double-tick survives (idempotent, forward-only).
        memberRepo.advanceDeliveredMarker(m.getConversationId(), userId, messageId);
        // Don't leak receipts on a pending request / restricted thread, or if the
        // user turned read receipts off (they don't give the delivered signal either).
        if (relationships.suppressEphemeral(m.getConversationId(), userId)) return;
        if (!chatSettings.readReceiptsEnabled(userId)) return;
        // Symmetric: only members who ALSO share read receipts receive the double-tick,
        // so a peer who turned receipts off never gets one (for a DM that's the peer
        // iff both share; for a group, the opted-in subset).
        List<UUID> recipients = chatSettings.receiptRecipients(
                memberRepo.findActiveMemberIds(m.getConversationId()), userId);
        if (recipients.isEmpty()) return;
        broadcaster.broadcast(recipients, ChatRealtimeEvent.builder()
                .eventType(ChatRealtimeEventType.RECEIPT_DELIVERED)
                .conversationId(m.getConversationId())
                .messageId(messageId).userId(userId)
                .build());
    }

    // ── SEEN BY (group read receipts) ───────────────────────────────────────────────

    /** Members who have seen a message (read marker ≥ it), excluding the sender and
     *  anyone who has read receipts turned off. Empty if the caller has receipts off
     *  (symmetric — you can't see what you won't share). */
    @Transactional(readOnly = true)
    public List<ak.dev.nibras.app.chat.dto.response.ParticipantSummary> seenBy(long messageId, UUID userId) {
        MessageByIdEntity m = requireReadableMessage(messageId, userId);
        // Same baseline suppression as the realtime receipt paths: a pending request or
        // a restricted DM must not leak the peer's read state via this pull path.
        if (relationships.suppressEphemeral(m.getConversationId(), userId)) return List.of();
        if (!chatSettings.readReceiptsEnabled(userId)) return List.of();
        List<UUID> seers = memberRepo.findSeenBy(m.getConversationId(), messageId, m.getSenderId());
        if (seers.isEmpty()) return List.of();
        Set<UUID> sharing = chatSettings.receiptSharersAmong(seers);
        List<UUID> visible = seers.stream().filter(sharing::contains).toList();
        if (visible.isEmpty()) return List.of();
        Map<UUID, User> users = loadUsers(new HashSet<>(visible));
        return visible.stream().map(id -> mapper.toParticipant(users.get(id)))
                .filter(java.util.Objects::nonNull).toList();
    }

    // ── DELETE FOR ME (per-message hide) ─────────────────────────────────────────────

    /** Hide a single message for the caller only ("delete for me") — the message
     *  stays in the timeline for everyone else. Any readable member may hide any
     *  message on their own side. */
    @Transactional
    public void deleteForMe(long messageId, UUID userId) {
        MessageByIdEntity m = messageByIdRepo.findById(messageId)
                .orElseThrow(() -> new ResourceNotFoundException("Message", "id", messageId));
        memberRepo.findMember(m.getConversationId(), userId)
                .filter(ConversationMember::canRead)
                .orElseThrow(() -> new ForbiddenException(
                        ChatMessages.NOT_A_MEMBER_MSG, ChatMessages.NOT_A_MEMBER));
        if (hiddenRepo.existsByUserIdAndMessageId(userId, messageId)) return; // idempotent
        hiddenRepo.insert(ak.dev.nibras.app.chat.entity.HiddenMessage.of(userId, messageId, m.getConversationId()));
    }

    // ── PIN / UNPIN ──────────────────────────────────────────────────────────────────

    @Transactional
    public void pinMessage(UUID conversationId, long messageId, UUID userId) {
        pinMessage(conversationId, messageId, userId, null);
    }

    /**
     * Pins a message. In a group at most {@code nibras.chat.groups.max-pins} (default 3) may be pinned at once, and a
     * pin may expire (24 h / 7 d / 30 d). {@code expiryHours} null or 0 = until unpinned.
     */
    @Transactional
    public void pinMessage(UUID conversationId, long messageId, UUID userId, Integer expiryHours) {
        Conversation convo = requirePinnable(conversationId, userId);
        if (expiryHours != null && expiryHours != 0 && !groupProps.getPinExpiryHours().contains(expiryHours)) {
            throw new BadRequestException("Choose a pin duration of 24 hours, 7 days, 30 days or until unpinned.");
        }
        MessageByIdEntity m = messageByIdRepo.findById(messageId)
                .filter(x -> conversationId.equals(x.getConversationId()) && !Boolean.TRUE.equals(x.getDeleted()))
                .orElseThrow(() -> new ResourceNotFoundException("Message", "id", messageId));
        if (pinRepo.findByConversationIdAndMessageId(conversationId, messageId).isPresent()) return; // idempotent
        if (convo.isGroup() && groupProps.isEnabled() && groupStore.pinCount(conversationId) >= groupProps.getMaxPins()) {
            throw new ak.dev.nibras.app.common.exception.BadRequestException(
                    "You can pin up to " + groupProps.getMaxPins() + " messages. Unpin one first.", "PIN_LIMIT");
        }
        pinRepo.save(ConversationPin.builder()
                .conversationId(conversationId).messageId(m.getMessageId()).pinnedBy(userId)
                .expiresAt(expiryHours == null || expiryHours == 0 ? null : LocalDateTime.now().plusHours(expiryHours))
                .build());
        Map<String, Object> pp = new LinkedHashMap<>();
        pp.put("actor", senderLabel(userId));
        systemMessages.write(conversationId, SystemEventType.PINNED, userId,
                ak.dev.nibras.app.chat.group.GroupI18n.english("chat.group.message_pinned", pp),
                ak.dev.nibras.app.chat.group.GroupI18n.paramsJson("chat.group.message_pinned", pp), null, null);
        if (convo.isGroup()) groupStore.audit(conversationId, userId, "MESSAGE_PINNED", null, "{}");
        broadcaster.broadcast(memberRepo.findReadableMemberIds(conversationId), ChatRealtimeEvent.builder()
                .eventType(ChatRealtimeEventType.CONVERSATION_UPDATED)
                .conversationId(conversationId).messageId(messageId).memberChange("PINNED")
                .build());
        broadcaster.broadcast(memberRepo.findReadableMemberIds(conversationId), ChatRealtimeEvent.builder()
                .eventType(ChatRealtimeEventType.PIN_CHANGED)
                .conversationId(conversationId).messageId(messageId).memberChange("PINNED")
                .build());
    }

    @Transactional
    public void unpinMessage(UUID conversationId, long messageId, UUID userId) {
        requirePinnable(conversationId, userId);
        if (pinRepo.deletePin(conversationId, messageId) > 0) {
            Map<String, Object> up = new LinkedHashMap<>();
            up.put("actor", senderLabel(userId));
            systemMessages.write(conversationId, SystemEventType.UNPINNED, userId,
                    ak.dev.nibras.app.chat.group.GroupI18n.english("chat.group.message_unpinned", up),
                    ak.dev.nibras.app.chat.group.GroupI18n.paramsJson("chat.group.message_unpinned", up), null, null);
            broadcaster.broadcast(memberRepo.findReadableMemberIds(conversationId), ChatRealtimeEvent.builder()
                    .eventType(ChatRealtimeEventType.CONVERSATION_UPDATED)
                    .conversationId(conversationId).messageId(messageId).memberChange("UNPINNED")
                    .build());
        }
    }

    /** Active membership + (for groups) the {@code whoCanPin} permission. */
    private Conversation requirePinnable(UUID conversationId, UUID userId) {
        Conversation convo = conversationRepo.findById(conversationId)
                .filter(c -> c.getDeletedAt() == null)
                .orElseThrow(() -> new ResourceNotFoundException("Conversation", "id", conversationId));
        ConversationMember me = memberRepo.findMember(conversationId, userId)
                .filter(ConversationMember::isActive)
                .orElseThrow(() -> new ForbiddenException(
                        ChatMessages.NOT_AN_ACTIVE_MEMBER_MSG, ChatMessages.NOT_A_MEMBER));
        if (convo.isGroup()
                && !GroupPermissions.can(me.getRole(), GroupAction.PIN_MESSAGE, null, convo.getGroupSettings())) {
            throw new ForbiddenException(
                    ChatMessages.PIN_GROUP_FORBIDDEN_MSG, ChatMessages.ADMINS_ONLY);
        }
        return convo;
    }

    // ── internals ────────────────────────────────────────────────────────────────────

    /**
     * Writes the twin Cassandra rows and advances the inbox pointer. Returns the
     * mapped response.
     *
     * <p>{@code moderation} decides whether this is a publication or a hold. On a
     * hold the rows are written with the held marker and every step that pushes
     * the text outward — search indexing, the shared-media gallery, the real inbox
     * preview — is skipped;
     * {@code ChatMessageModerationApplier} runs them if the verdict clears.</p>
     */
    private MessageResponse persist(Conversation convo, UUID senderId, long messageId, String type,
                                    String body, List<MediaRef> media, Set<UUID> mentions,
                                    Long replyToId, UUID forwardedFrom, String pollJson,
                                    String locationJson, String contactJson, String shareJson,
                                    ModerationOutcome moderation) {
        boolean held = moderation != null && moderation.held();
        boolean limited = moderation != null && moderation.limited();      // text moderation v2
        String moderationMarker = ChatModeration.marker(moderation);
        int bucket = ChatBuckets.bucketOf(messageId);
        Instant now = Instant.now();

        // Sender loaded up-front: the response needs it anyway.
        Map<UUID, User> users = loadUsers(Set.of(senderId));
        MessageByConversationEntity row = MessageByConversationEntity.builder()
                .conversationId(convo.getId()).bucket(bucket).messageId(messageId)
                .senderId(senderId).type(type).body(emptyToNull(body))
                .media(media == null || media.isEmpty() ? null : media)
                .replyToId(replyToId).forwardedFrom(forwardedFrom)
                .mentions(mentions == null || mentions.isEmpty() ? null : mentions)
                .poll(pollJson)
                .location(locationJson).contact(contactJson).share(shareJson)
                .deleted(false).createdAt(now).moderationStatus(moderationMarker)
                .limited(limited ? Boolean.TRUE : null)
                // A held row has not been fanned out; the applier flips this when it is.
                .delivered(!held)
                .build();
        MessageByIdEntity byId = MessageByIdEntity.builder()
                .messageId(messageId).conversationId(convo.getId()).bucket(bucket)
                .senderId(senderId).type(type).body(emptyToNull(body))
                .media(media == null || media.isEmpty() ? null : media)
                .replyToId(replyToId).forwardedFrom(forwardedFrom)
                .mentions(mentions == null || mentions.isEmpty() ? null : mentions)
                .poll(pollJson)
                .location(locationJson).contact(contactJson).share(shareJson)
                .deleted(false).createdAt(now).moderationStatus(moderationMarker)
                .limited(limited ? Boolean.TRUE : null)
                // A held row has not been fanned out; the applier flips this when it is.
                .delivered(!held)
                .build();
        // Disappearing messages: write with a Cassandra TTL so the rows auto-delete.
        int ttl = convo.getDisappearingSeconds();
        if (ttl > 0) {
            var opts = org.springframework.data.cassandra.core.InsertOptions.builder()
                    .ttl(java.time.Duration.ofSeconds(ttl)).build();
            cassandraOps.insert(row, opts);
            cassandraOps.insert(byId, opts);
            if (forwardedFrom == null && media != null && !media.isEmpty()) {
                // The message row expires by TTL; its stored files must go at the same moment.
                List<String> keys = new ArrayList<>();
                for (MediaRef ref : media) { keys.add(ref.getStorageKey()); keys.add(ref.getThumbnailKey()); }
                expiringFiles.register(convo.getId(), messageId, keys, LocalDateTime.ofInstant(now, ZoneOffset.UTC).plusSeconds(ttl));
            }
        } else {
            messageRepo.save(row);
            messageByIdRepo.save(byId);
        }

        // For a disappearing conversation the Postgres inbox preview must not persist
        // the body (no TTL there) — store a non-revealing placeholder instead. A held
        // message uses the same placeholder for the same reason: the pointer still
        // has to advance (it drives ordering, gap sync and hasUnread) but the text
        // is not cleared to leave Cassandra yet.
        String inboxPreview = (ttl > 0 || held || limited)
                ? disappearingPreview(type, media) : previewOf(body, type, media);
        // A held message names no sender in the list yet: the other members cannot see it until it is released.
        conversationRepo.advanceLastMessage(convo.getId(), messageId,
                LocalDateTime.ofInstant(now, ZoneOffset.UTC), inboxPreview, held ? null : senderId);

        // The sender has, by definition, "read" their own message — advance their
        // own marker so they're never shown as unread on their own latest message
        // (and hasUnread stays false for them). Covers send and forward.
        memberRepo.advanceOwnMarker(convo.getId(), senderId, messageId);
        unreadBadge.invalidate(senderId);

        // Index for full-text search (async, best-effort — never blocks the send).
        // Never index a disappearing message: Elasticsearch has no TTL, so its body
        // would outlive the Cassandra row it "disappears" with.
        if (ttl <= 0 && !held && !limited) chatSearch.indexAsync(byId);

        // Shared-media gallery index (one row per attachment + a LINK row for
        // bodies carrying a URL). Skipped for disappearing conversations: the
        // gallery table has no TTL, so its rows must not outlive the message.
        if (ttl <= 0 && !held) writeGalleryRows(convo.getId(), messageId, limited ? null : body, media, now);

        ReplyPreview replyPreview = replyToId == null ? null
                : mapper.toReplyPreview(messageByIdRepo.findById(replyToId).orElse(null));
        // The send echo carries the freshly-created poll (zero votes) so clients
        // render without a re-fetch.
        ChatMapper.MessageExtras extras = new ChatMapper.MessageExtras(
                pollJson != null ? pollService.renderFor(byId, senderId) : null);
        // The echo goes back to the sender, who always sees their own text even
        // while it is held.
        return mapper.toMessage(row, users, List.of(), replyPreview, false, extras, senderId);
    }

    /**
     * Every user-authored text field of a send, as one submission. Poll questions,
     * option labels, venue names and contact names are all free text a sender
     * controls, so they are all scored — separately, never concatenated, so the
     * review queue can point at the exact field that tripped.
     *
     * <p>{@code SystemMessageService.write} is deliberately absent from this
     * pipeline. It bypasses {@link #persist} and its bodies are platform-composed,
     * with the only user-controlled part being an embedded group title —
     * and that title is moderated where it is set
     * ({@code ConversationService}), so scoring it again here would double-charge the
     * same text and produce a second case nobody can act on.</p>
     */
    private ModerationSubmission submissionFor(long messageId, UUID senderId, Conversation convo,
                                               String body, PollCreateDto poll,
                                               LocationDto location, ContactDto contact) {
        ModerationSubmission submission = ModerationSubmission.of(
                        ModeratedEntityType.CHAT_MESSAGE, Long.toString(messageId), senderId)
                .parent(convo.getId().toString())
                .field("body", body);
        if (poll != null) {
            submission.field("poll_question", poll.getQuestion())
                    .fields("poll_option", poll.getOptions());
        }
        if (location != null) {
            submission.field("location_name", location.getName())
                    .field("location_address", location.getAddress());
        }
        if (contact != null) {
            submission.field("contact_first_name", contact.getFirstName())
                    .field("contact_last_name", contact.getLastName());
        }
        return submission;
    }

    /**
     * Runs the publication side effects {@link #persist} skipped while a message
     * was held for automated moderation: search indexing, the shared-media gallery,
     * the real inbox preview, delivery and bells.
     *
     * <p>Called by {@code ChatMessageModerationApplier} once a deferred verdict
     * lands, so there is exactly one implementation of the delivery fan-out rather
     * than two that can drift. The send context is re-derived from the persisted
     * rows instead of being stored; the one thing that cannot be recovered is
     * whether a DM was routed to the requests tray, so an approved held message is
     * dispatched as a normal delivery. The request row was created before the
     * Cassandra write, so the tray placement is right either way — only the bell
     * kind differs.</p>
     *
     * <p>Whether this is a first delivery or the release of an edit comes from the
     * row's own {@code delivered} flag, not from the case revision or
     * {@code editedAt}. Neither of those can tell apart "held at send, then
     * edited" from "delivered, then edited into a hold" — and the two need
     * opposite treatment. Getting it wrong either double-fans-out a message or,
     * worse, never delivers one at all.</p>
     */
    @Transactional
    public void publishModeratedMessage(long messageId) {
        MessageByIdEntity m = messageByIdRepo.findById(messageId).orElse(null);
        if (m == null || Boolean.TRUE.equals(m.getDeleted())) return;   // deleted while held
        // NULL means the row predates moderation, and those were all delivered.
        boolean edited = m.getDelivered() == null || Boolean.TRUE.equals(m.getDelivered());
        Conversation convo = conversationRepo.findById(m.getConversationId())
                .filter(c -> c.getDeletedAt() == null).orElse(null);
        if (convo == null) return;

        // Elasticsearch has no TTL, so a disappearing message is never indexed and
        // never gets gallery rows — clearing moderation does not change that.
        boolean disappearing = convo.getDisappearingSeconds() > 0;
        boolean limitedText = Boolean.TRUE.equals(m.getLimited());          // text moderation v2: never in search, previews or the gallery
        if (!disappearing && !limitedText) chatSearch.indexAsync(m);

        if (edited) {
            // A held edit swapped the inbox preview for the placeholder; the released text takes its place again
            // (a no-op once a newer message owns the pointer).
            conversationRepo.refreshLastMessagePreview(convo.getId(), messageId, disappearing || limitedText
                    ? disappearingPreview(m.getType(), m.getMedia()) : previewOf(m.getBody(), m.getType(), m.getMedia()));
            broadcastEdit(m.getConversationId(), messageId, m.getBody(),
                    m.getEditedAt() != null ? m.getEditedAt() : Instant.now());
            return;
        }

        Instant createdAt = m.getCreatedAt() != null ? m.getCreatedAt() : Instant.now();
        if (!disappearing) {
            writeGalleryRows(convo.getId(), messageId, limitedText ? null : m.getBody(), m.getMedia(), createdAt);
        }

        String preview = disappearing || limitedText
                ? disappearingPreview(m.getType(), m.getMedia())
                : previewOf(m.getBody(), m.getType(), m.getMedia());
        // advanceLastMessage cannot be reused here: the pointer already moved to
        // this message at hold time, so its "only move forward" guard makes it a
        // no-op and the placeholder preview would stick. This swaps the preview in
        // place, and only while this message is still the newest one.
        conversationRepo.refreshLastMessagePreview(convo.getId(), messageId, preview);
        conversationRepo.setLastMessageSender(convo.getId(), messageId, m.getSenderId());

        MessageResponse response = mapById(messageId, m.getSenderId());
        if (response == null) return;
        // Released: numbered now, after everything already visible, so catch-up by number cannot skip it.
        response = response.withSeq(seqStore.assign(convo.getId(), messageId));
        UUID directPeer = convo.isDirect() ? directPeerOrNull(convo.getId(), m.getSenderId()) : null;
        dispatch(convo, m.getSenderId(), directPeer, SendDecision.ALLOW, null, false,
                response, preview, false);

        // Stamped only after the fan-out actually ran, so a failure mid-dispatch
        // leaves the row re-drivable rather than silently marked delivered.
        markDelivered(m);
    }

    /** Flips both denormalised rows' {@code delivered} flag. */
    private void markDelivered(MessageByIdEntity m) {
        try {
            messageByIdRepo.setDelivered(m.getMessageId(), true);
            messageRepo.setDelivered(m.getConversationId(), m.getBucket(), m.getMessageId(), true);
        } catch (Exception ex) {
            log.warn("[CHAT] could not stamp delivered on {}: {}", m.getMessageId(), ex.getMessage());
        }
    }

    /** Write the (conversation, kind)-partitioned gallery rows for a new message. */
    private void writeGalleryRows(UUID conversationId, long messageId, String body,
                                  List<MediaRef> media, Instant now) {
        try {
            List<ak.dev.nibras.app.chat.cassandra.entity.MediaByConversationEntity> rows = new ArrayList<>();
            if (media != null) {
                for (int i = 0; i < media.size(); i++) {
                    String kind = media.get(i).getKind();
                    if (!StringUtils.hasText(kind)) continue;
                    rows.add(ak.dev.nibras.app.chat.cassandra.entity.MediaByConversationEntity.builder()
                            .conversationId(conversationId).kind(kind)
                            .messageId(messageId).mediaIndex(i).createdAt(now)
                            .build());
                }
            }
            if (MessageLinks.hasLink(body)) {
                rows.add(ak.dev.nibras.app.chat.cassandra.entity.MediaByConversationEntity.builder()
                        .conversationId(conversationId).kind("LINK")
                        .messageId(messageId).mediaIndex(0).createdAt(now)
                        .build());
            }
            if (!rows.isEmpty()) mediaGalleryRepo.saveAll(rows);
        } catch (Exception e) {
            log.debug("[CHAT] gallery index write failed for {}: {}", messageId, e.getMessage());
        }
    }

    /** Remove a deleted message's gallery rows (kinds derived from its content). */
    /**
     * Remove the stored objects behind a deleted message's attachments —
     * pipeline assets by id (all renditions, via the media.delete queue),
     * legacy uploads by key. Forwarded messages share MediaRefs with their
     * source, so they keep their objects; the rare orphan is the reconcile
     * job's business, a dangling ref would be a correctness bug.
     */
    private void dropStoredMedia(MessageByIdEntity m) {
        if (m.getForwardedFrom() != null) return;
        if (m.getMedia() == null || m.getMedia().isEmpty()) return;
        for (MediaRef ref : m.getMedia()) {
            try {
                mediaIngest.deleteByStorageKey(ref.getStorageKey());
                if (ref.getThumbnailKey() != null
                        && ak.dev.nibras.app.media.service.MediaIngestService
                                .assetIdFromKey(ref.getThumbnailKey()) == null) {
                    // Legacy client-uploaded thumbnail — its own object.
                    mediaIngest.deleteByStorageKey(ref.getThumbnailKey());
                }
            } catch (Exception e) {
                log.warn("[CHAT] media delete for message {} failed: {}", m.getMessageId(), e.getMessage());
            }
        }
    }

    private void dropGalleryRows(MessageByIdEntity m) {
        try {
            Set<String> kinds = new HashSet<>();
            if (m.getMedia() != null) {
                for (MediaRef ref : m.getMedia()) {
                    if (StringUtils.hasText(ref.getKind())) kinds.add(ref.getKind());
                }
            }
            if (MessageLinks.hasLink(m.getBody())) kinds.add("LINK");
            for (String kind : kinds) {
                mediaGalleryRepo.deleteForMessage(m.getConversationId(), kind, m.getMessageId());
            }
        } catch (Exception e) {
            log.debug("[CHAT] gallery index cleanup failed for {}: {}", m.getMessageId(), e.getMessage());
        }
    }

    /** Unread fan-out, realtime broadcast, and offline notifications. A silent
     *  post ({@code silent=true}) delivers and counts normally but never pushes
     *  a bell notification. */
    private void dispatch(Conversation convo, UUID senderId, UUID directPeer, SendDecision decision,
                          MessageRequest request, boolean requestJustCreated,
                          MessageResponse response, String preview, boolean silent) {
        UUID conversationId = convo.getId();

        // Recipients for realtime + unread. Readable members (ACTIVE + RESTRICTED)
        // so a read-only group member still receives new messages, edits, deletes,
        // reactions and unread consistently.
        List<UUID> recipients = (decision == SendDecision.ROUTE_TO_REQUEST
                || decision == SendDecision.DELIVER_RESTRICTED)
                ? new ArrayList<>(List.of(directPeer))
                : memberRepo.findReadableMemberIds(conversationId);

        // Eager unread fan-out only for small conversations, and only for a
        // normally-delivered message — a hidden request or a muted restricted
        // message must not inflate the recipient's badge.
        boolean smallEnough = convo.getMemberCount() <= LARGE_GROUP_CUTOFF;
        if (smallEnough && decision == SendDecision.ALLOW) {
            memberRepo.bumpUnreadForOthers(conversationId, senderId);
        }

        // Realtime message.new.
        ChatRealtimeEvent newEvt = ChatRealtimeEvent.builder()
                .eventType(ChatRealtimeEventType.MESSAGE_NEW)
                .conversationId(conversationId).message(response)
                .build();
        if (decision == SendDecision.ROUTE_TO_REQUEST) {
            // The peer (into their Requests tray) + the sender's own other devices.
            broadcaster.broadcast(List.of(directPeer, senderId), newEvt);
            if (request != null && requestJustCreated) {
                User requester = userRepository.findById(senderId).orElse(null);
                broadcaster.broadcastTo(directPeer, ChatRealtimeEvent.builder()
                        .eventType(ChatRealtimeEventType.REQUEST_NEW)
                        .conversationId(conversationId)
                        .request(mapper.toMessageRequest(request, requester))
                        .build());
            }
        } else if (decision == SendDecision.DELIVER_RESTRICTED) {
            // The peer's restricted tray + the sender's own devices (the sender
            // never learns they were restricted).
            broadcaster.broadcast(List.of(directPeer, senderId), newEvt);
        } else {
            // Deliver to all members INCLUDING the sender's other devices (clients
            // dedupe by messageId), so multi-device stays in sync.
            broadcaster.broadcast(recipients, newEvt);
        }

        // @mention bells first — high-signal, so they cut through mute, presence
        // and the group-size cutoff (Telegram semantics). Only members who can
        // read the message qualify; silent sends stay fully silent; mentioned
        // members are excluded from the generic bells below so one message
        // never produces two rows for the same person.
        Set<UUID> mentionBelled = Set.of();
        if (decision == SendDecision.ALLOW && !silent
                && response != null && response.mentions() != null && !response.mentions().isEmpty()) {
            Set<UUID> members = Set.copyOf(recipients);
            Set<UUID> targets = new HashSet<>();
            for (UUID m : response.mentions()) {
                if (!m.equals(senderId) && members.contains(m)) targets.add(m);
            }
            if (!targets.isEmpty()) {
                String label = labelOf(response);
                for (UUID r : targets) {
                    chatNotifications.notifyMessageMention(r, senderId, conversationId,
                            label, preview);
                }
                mentionBelled = targets;
            }
        }

        // Group extras: mention badges (one UPDATE) and @everyone bells in batches — see GroupFanoutService.
        if (convo.isGroup() && decision == SendDecision.ALLOW) {
            groupFanout.afterSend(convo, senderId, response, preview, silent, recipients);
        }

        // Bell notifications (skip restricted; request → one MESSAGE_REQUEST).
        // The sender label comes from the already-hydrated response — no extra read.
        if (decision == SendDecision.ROUTE_TO_REQUEST) {
            if (requestJustCreated) {
                chatNotifications.notifyMessageRequest(directPeer, senderId, conversationId, labelOf(response));
            }
        } else if (decision == SendDecision.ALLOW && smallEnough) {
            String label = labelOf(response);
            List<UUID> others = recipients.stream().filter(r -> !r.equals(senderId)).toList();
            unreadBadge.invalidateAll(others);                    // one DEL, not one per member
            if (!silent) {
                Set<UUID> online = presence.onlineAmong(others);  // one MGET, not one per member
                Set<UUID> muted  = new HashSet<>(memberRepo.findCurrentlyMutedIds(conversationId));
                // "Mentions only" members hear about @mentions (handled above) and nothing else.
                if (convo.isGroup()) muted.addAll(groupStore.mentionsOnlyMembers(conversationId));
                List<UUID> bellTargets = new ArrayList<>(others.size());
                for (UUID r : others) {
                    if (!online.contains(r) && !muted.contains(r) && !mentionBelled.contains(r)) bellTargets.add(r);
                }
                if (convo.isGroup() && groupProps.isEnabled() && bellTargets.size() > groupProps.getAsyncFanoutThreshold()) {
                    // Big group: batched jobs on the queue, not a loop inside the sender's request.
                    groupFanout.enqueueBells("MESSAGE", conversationId, senderId, label, preview, bellTargets);
                } else {
                    for (UUID r : bellTargets) chatNotifications.notifyNewMessage(r, senderId, conversationId, label, preview);
                }
            }
        }
    }

    private static String labelOf(MessageResponse response) {
        return response != null && response.senderUsername() != null
                ? "@" + response.senderUsername() : "Someone";
    }

    private void authorizeGroupSend(ConversationMember member, Conversation convo) {
        if (member.getStatus() == MemberStatus.LEFT || member.getStatus() == MemberStatus.REMOVED) {
            throw new ForbiddenException(ChatMessages.NOT_A_MEMBER_MSG, ChatMessages.NOT_A_MEMBER);
        }
        if (member.getStatus() == MemberStatus.RESTRICTED) {
            throw new ForbiddenException(ChatMessages.RESTRICTED_POSTING_MSG, ChatMessages.READ_ONLY);
        }
        if (!GroupPermissions.can(member.getRole(), GroupAction.SEND_MESSAGE, null, convo.getGroupSettings())) {
            throw new ForbiddenException(ChatMessages.ADMINS_ONLY_SEND_MSG, ChatMessages.ADMINS_ONLY);
        }
        // Slow mode: non-admin group members get one message per window.
        if (convo.isGroup() && convo.getGroupSettings() != null && !member.isAdminOrOwner()) {
            int slow = convo.getGroupSettings().getSlowModeSeconds();
            if (slow > 0) {
                rateLimiter.check("chat-slow-" + convo.getId(), member.getId().getUserId(),
                        1, Duration.ofSeconds(slow));
            }
        }
    }

    /** Serialize a typed payload (location/contact) enforcing type ↔ payload pairing. */
    private String payloadJson(boolean typeMatches, Object payload, String typeName, String field) {
        if (payload == null) {
            if (typeMatches) throw new BadRequestException(
                    ChatMessages.TYPED_PAYLOAD_REQUIRED_MSG.formatted(typeName, field));
            return null;
        }
        if (!typeMatches) throw new BadRequestException(
                ChatMessages.TYPED_PAYLOAD_MISMATCH_MSG.formatted(field, typeName));
        try {
            return objectMapper.writeValueAsString(payload);
        } catch (Exception e) {
            throw new BadRequestException(ChatMessages.TYPED_PAYLOAD_STORE_FAILED_MSG.formatted(field));
        }
    }

    private RequestOutcome ensureRequestAndCap(Conversation convo, UUID senderId, UUID peerId, long messageId) {
        MessageRequest existing = messageRequestRepo.findByConversationId(convo.getId()).orElse(null);
        if (existing == null) {
            MessageRequest r = MessageRequest.builder()
                    .conversationId(convo.getId())
                    .requesterId(senderId).recipientId(peerId)
                    .status(MessageRequestStatus.PENDING)
                    .firstMessageId(messageId).messageCount(1)
                    .build();
            return new RequestOutcome(messageRequestRepo.save(r), true);
        }
        if (existing.getStatus() != MessageRequestStatus.PENDING) {
            // Declined/blocked (accepted would not route here) — refuse further sends.
            throw new ForbiddenException(
                    ChatMessages.INTERACTION_NOT_ALLOWED_MSG, ChatMessages.REQUEST_LIMIT_REACHED);
        }
        if (existing.getMessageCount() >= STRANGER_MESSAGE_CAP) {
            throw new ForbiddenException(
                    ChatMessages.STRANGER_CAP_REACHED_MSG, ChatMessages.REQUEST_LIMIT_REACHED);
        }
        existing.setMessageCount(existing.getMessageCount() + 1);
        return new RequestOutcome(messageRequestRepo.save(existing), false);
    }

    private void broadcastReaction(UUID conversationId, long messageId, UUID userId, String emoji, boolean added) {
        List<UUID> recipients = memberRepo.findReadableMemberIds(conversationId);
        broadcaster.broadcast(recipients, ChatRealtimeEvent.builder()
                .eventType(ChatRealtimeEventType.MESSAGE_REACTION)
                .conversationId(conversationId)
                .messageId(messageId).userId(userId).emoji(emoji).added(added)
                .build());
    }

    private MessageByIdEntity requireReadableMessage(long messageId, UUID userId) {
        MessageByIdEntity m = messageByIdRepo.findById(messageId)
                .orElseThrow(() -> new ResourceNotFoundException("Message", "id", messageId));
        memberRepo.findMember(m.getConversationId(), userId)
                .filter(ConversationMember::canRead)
                .orElseThrow(() -> new ForbiddenException(
                        ChatMessages.NOT_A_MEMBER_MSG, ChatMessages.NOT_A_MEMBER));
        return m;
    }

    /** Like {@link #requireReadableMessage} but rejects read-only (RESTRICTED)
     *  members — reacting is an interaction, not a read. */
    private MessageByIdEntity requirePostableMessage(long messageId, UUID userId) {
        MessageByIdEntity m = messageByIdRepo.findById(messageId)
                .orElseThrow(() -> new ResourceNotFoundException("Message", "id", messageId));
        // Same gate as send/edit: no writes into a soft-deleted conversation.
        requireLiveConversation(m.getConversationId());
        ConversationMember mem = memberRepo.findMember(m.getConversationId(), userId)
                .orElseThrow(() -> new ForbiddenException(
                        ChatMessages.NOT_A_MEMBER_MSG, ChatMessages.NOT_A_MEMBER));
        if (!mem.isActive()) {
            throw new ForbiddenException(
                    ChatMessages.RESTRICTED_INTERACTING_MSG, ChatMessages.READ_ONLY);
        }
        return m;
    }

    /** The conversation exists and is not soft-deleted (owner-deleted or
     *  retired for purge) — the gate every WRITE path must pass. */
    private void requireLiveConversation(UUID conversationId) {
        conversationRepo.findById(conversationId)
                .filter(c -> c.getDeletedAt() == null)
                .orElseThrow(() -> new ResourceNotFoundException("Conversation", "id", conversationId));
    }

    /** Like {@link #otherDirectMember} but tolerant of a peer that is gone — the
     *  deferred publication path must not fail over a half-emptied DM. */
    private UUID directPeerOrNull(UUID conversationId, UUID me) {
        return memberRepo.findAllByConversation(conversationId).stream()
                .map(m -> m.getId().getUserId())
                .filter(id -> !id.equals(me))
                .findFirst().orElse(null);
    }

    private UUID otherDirectMember(UUID conversationId, UUID me) {
        return memberRepo.findAllByConversation(conversationId).stream()
                .map(m -> m.getId().getUserId())
                .filter(id -> !id.equals(me))
                .findFirst()
                .orElseThrow(() -> new BadRequestException(ChatMessages.DIRECT_NO_PEER_MSG));
    }

    private List<MediaRef> buildMedia(List<MediaRefDto> dtos) {
        if (dtos == null || dtos.isEmpty()) return null;
        List<MediaRef> out = new ArrayList<>(dtos.size());
        for (MediaRefDto d : dtos) {
            out.add(MediaRef.builder()
                    .kind(d.getKind())
                    .storageKey(d.getStorageKey())
                    .url(resolveUrl(d.getUrl(), d.getStorageKey()))
                    .thumbnailKey(d.getThumbnailKey())
                    .thumbnailUrl(resolveUrl(d.getThumbnailUrl(), d.getThumbnailKey()))
                    .mime(d.getMime()).bytes(d.getBytes())
                    .width(d.getWidth()).height(d.getHeight())
                    .durationMs(d.getDurationMs()).waveform(d.getWaveform())
                    .fileName(d.getFileName()).altText(d.getAltText())
                    .build());
        }
        return out;
    }

    private String resolveUrl(String url, String key) {
        if (StringUtils.hasText(url)) return url;
        if (StringUtils.hasText(key)) {
            try { return storageService.getPublicUrl(key); } catch (Exception ignored) { /* fall through */ }
        }
        return null;
    }

    private Set<UUID> resolveMentions(String body) {
        if (!StringUtils.hasText(body)) return null;
        var parsed = MentionExtractor.extract(body);
        if (parsed.getUsernames().isEmpty()) return null;
        List<User> users = userRepository.findAllByUsernameIn(parsed.getUsernames());
        if (users.isEmpty()) return null;
        return users.stream().map(User::getId).collect(Collectors.toSet());
    }

    private Map<UUID, User> loadUsers(Set<UUID> ids) {
        if (ids == null || ids.isEmpty()) return Map.of();
        return userRepository.findActiveByIdIn(ids).stream()
                .collect(Collectors.toMap(User::getId, u -> u));
    }

    private String senderLabel(UUID senderId) {
        return userRepository.findById(senderId).map(u -> "@" + u.getUsername()).orElse("Someone");
    }

    private MessageResponse mapById(long messageId, UUID viewerId) {
        MessageByIdEntity m = messageByIdRepo.findById(messageId).orElse(null);
        if (m == null) return null;
        Map<UUID, User> users = loadUsers(Set.of(m.getSenderId()));
        ReplyPreview reply = m.getReplyToId() == null ? null
                : mapper.toReplyPreview(messageByIdRepo.findById(m.getReplyToId()).orElse(null));
        return mapper.toMessage(m, users, reactionService.detailFor(messageId, viewerId), reply,
                false, null, viewerId);
    }

    private MessageResponse echoExisting(long existingId, UUID senderId, UUID conversationId, SendMessageRequest req) {
        MessageResponse mapped = mapById(existingId, senderId);
        if (mapped != null) return mapped.withSeq(seqStore.seqsOf(List.of(existingId)).get(existingId));
        // Winner still writing — echo from the request so the client can reconcile.
        return new MessageResponse(existingId, conversationId, senderId, null, null,
                req.getType() != null ? req.getType().name() : MessageType.TEXT.name(),
                req.getBody(), List.of(), req.getReplyToId(), null, null, null, List.of(),
                null, false, null, Instant.now(), false, null, null, null);
    }

    private String previewOf(String body, String type, List<MediaRef> media) {
        // CH1: a lock screen / notification shows only "Location" — no caption, no address, no map (spec §6.5).
        if ("LOCATION".equals(type) || "LIVE_LOCATION".equals(type)) return "📍 Location";
        if ("SHARE".equals(type) && !StringUtils.hasText(body)) return "🔗 Shared content";
        if (StringUtils.hasText(body)) {
            return body.length() <= 160 ? body : body.substring(0, 159) + "…";
        }
        String kind = (media != null && !media.isEmpty() && media.get(0).getKind() != null)
                ? media.get(0).getKind() : type;
        return switch (kind == null ? "" : kind) {
            case "IMAGE" -> "📷 Photo";
            case "VIDEO" -> "🎥 Video";
            case "VOICE" -> "🎤 Voice message";
            case "AUDIO" -> "🎵 Audio";
            case "GIF" -> "GIF";
            case "STICKER" -> "Sticker";
            case "POLL" -> "📊 Poll";
            case "FILE"  -> "📎 File";
            case "SYSTEM" -> "";
            default -> "";
        };
    }

    /** Non-revealing inbox/notification preview for a disappearing message — the media
     *  kind if any, else a generic label; never the body (which must not persist past
     *  the TTL in Postgres or a push notification). */
    private String disappearingPreview(String type, List<MediaRef> media) {
        String p = previewOf(null, type, media);
        return p.isEmpty() ? "🕓 Disappearing message" : p;
    }

    /** Remaining seconds of a disappearing message's TTL (0 if the conversation is not
     *  disappearing) — keeps an edited body expiring with the original row. */
    /**
     * Writes the "limited" flag of a delivered message into both tables (text moderation v2). {@code ttl > 0} = a disappearing message: the cell
     * is written USING TTL so it expires with the row (a plain UPDATE would leave a never-expiring cell and resurrect it). Clearing is a null write.
     */
    void applyLimited(MessageByIdEntity m, boolean limited, int ttl) {
        if (limited) {
            if (ttl > 0) {
                messageRepo.setLimitedWithTtl(m.getConversationId(), m.getBucket(), m.getMessageId(), ttl);
                messageByIdRepo.setLimitedWithTtl(m.getMessageId(), ttl);
            } else {
                messageRepo.setLimited(m.getConversationId(), m.getBucket(), m.getMessageId(), Boolean.TRUE);
                messageByIdRepo.setLimited(m.getMessageId(), Boolean.TRUE);
            }
            m.setLimited(Boolean.TRUE);
        } else if (Boolean.TRUE.equals(m.getLimited())) {
            messageRepo.setLimited(m.getConversationId(), m.getBucket(), m.getMessageId(), null);
            messageByIdRepo.setLimited(m.getMessageId(), null);
            m.setLimited(null);
        }
    }

    /**
     * A LATE check limited a message that was already delivered (the rescan lane): the flag is written, it leaves search and the inbox preview, and
     * every member is told with {@code message.updated {conversationId, messageId, limited:true}}, never with any text. Never clears or lowers.
     * Returns false when there is nothing to do.
     */
    public boolean limitDelivered(long messageId) {
        MessageByIdEntity m = messageByIdRepo.findById(messageId).orElse(null);
        if (m == null || Boolean.TRUE.equals(m.getDeleted()) || Boolean.TRUE.equals(m.getLimited())) return false;
        int ttl = remainingDisappearingTtl(m.getConversationId(), m.getCreatedAt(), Instant.now());
        applyLimited(m, true, ttl);
        chatSearch.deleteAsync(messageId);
        if (ttl <= 0) {
            conversationRepo.refreshLastMessagePreview(m.getConversationId(), messageId, disappearingPreview(m.getType(), m.getMedia()));
        }
        broadcaster.broadcast(memberRepo.findReadableMemberIds(m.getConversationId()),
                ChatRealtimeEvent.builder()
                        .eventType(ChatRealtimeEventType.MESSAGE_UPDATED)
                        .conversationId(m.getConversationId())
                        .messageId(messageId).limited(Boolean.TRUE)
                        .build());
        return true;
    }

    /**
     * Child-safety takedown of a delivered message (the rescan lane found it after delivery): the same tombstone the chat applier writes for a
     * rejection, the text leaves search, and the members get {@code message.deleted}. Returns false when there is nothing to do.
     */
    public boolean tombstoneDelivered(long messageId) {
        MessageByIdEntity m = messageByIdRepo.findById(messageId).orElse(null);
        if (m == null || Boolean.TRUE.equals(m.getDeleted())) return false;
        messageRepo.tombstone(m.getConversationId(), m.getBucket(), messageId);
        messageByIdRepo.tombstone(messageId);
        messageRepo.setModerationStatus(m.getConversationId(), m.getBucket(), messageId, "REJECTED");
        messageByIdRepo.setModerationStatus(messageId, "REJECTED");
        chatSearch.deleteAsync(messageId);
        conversationRepo.markLastMessageDeleted(m.getConversationId(), messageId, DELETED_PREVIEW);
        broadcaster.broadcast(memberRepo.findReadableMemberIds(m.getConversationId()),
                ChatRealtimeEvent.builder()
                        .eventType(ChatRealtimeEventType.MESSAGE_DELETED)
                        .conversationId(m.getConversationId())
                        .messageId(messageId)
                        .build());
        return true;
    }

    /** The reverse, for an overturned limit (appeal or review): clears the flag and tells the members with {@code limited:false}. */
    public boolean unlimit(long messageId) {
        MessageByIdEntity m = messageByIdRepo.findById(messageId).orElse(null);
        if (m == null || Boolean.TRUE.equals(m.getDeleted()) || !Boolean.TRUE.equals(m.getLimited())) return false;
        applyLimited(m, false, 0);
        broadcaster.broadcast(memberRepo.findReadableMemberIds(m.getConversationId()),
                ChatRealtimeEvent.builder()
                        .eventType(ChatRealtimeEventType.MESSAGE_UPDATED)
                        .conversationId(m.getConversationId())
                        .messageId(messageId).limited(Boolean.FALSE)
                        .build());
        return true;
    }

    private int remainingDisappearingTtl(UUID conversationId, Instant createdAt, Instant now) {
        Conversation convo = conversationRepo.findById(conversationId).orElse(null);
        if (convo == null || convo.getDisappearingSeconds() <= 0) return 0;
        long elapsed = createdAt == null ? 0 : Math.max(0, Duration.between(createdAt, now).getSeconds());
        return (int) Math.max(1, convo.getDisappearingSeconds() - elapsed);
    }

    private static String emptyToNull(String s) {
        return StringUtils.hasText(s) ? s : null;
    }

    private record RequestOutcome(MessageRequest request, boolean justCreated) {}
}
