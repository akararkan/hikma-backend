package ak.dev.nibras.app.chat.mapper;

import ak.dev.nibras.app.chat.cassandra.entity.MediaRef;
import ak.dev.nibras.app.chat.cassandra.entity.MessageByConversationEntity;
import ak.dev.nibras.app.chat.cassandra.entity.MessageByIdEntity;
import ak.dev.nibras.app.chat.dto.response.*;
import ak.dev.nibras.app.chat.entity.Conversation;
import ak.dev.nibras.app.chat.entity.ConversationMember;
import ak.dev.nibras.app.chat.entity.MessageRequest;
import ak.dev.nibras.app.chat.util.ChatModeration;
import ak.dev.nibras.app.research.service.S3StorageService;
import ak.dev.nibras.app.user.entity.User;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Hand-written entity → response mapper (no MapStruct in this codebase). Media
 * proxy URLs and group-avatar URLs are resolved from their storage keys here so
 * callers never touch storage internals.
 */
@Component
@RequiredArgsConstructor
public class ChatMapper {

    /** Optional: resolves SHARE cards per viewer. Absent in slim unit-test wiring ⇒ cards render as unavailable. */
    private ak.dev.nibras.app.sharing.ShareCardService shareCards;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setShareCards(ak.dev.nibras.app.sharing.ShareCardService shareCards) { this.shareCards = shareCards; }

    private ak.dev.nibras.app.chat.dto.response.ShareCardResponse shareCard(String type, String shareJson, UUID viewerId) {
        if (!"SHARE".equals(type)) return null;
        if (shareCards == null) return ak.dev.nibras.app.chat.dto.response.ShareCardResponse.unavailable(null, null, "NOT_VISIBLE");
        return shareCards.cardFor(shareJson, viewerId);
    }

    private final S3StorageService storageService;
    private final com.fasterxml.jackson.databind.ObjectMapper objectMapper;
    private final ak.dev.nibras.app.media.service.MediaSignedUrlService signer;
    private final ak.dev.nibras.app.chat.attachments.ChatMediaProperties mediaProps;

    private ak.dev.nibras.app.chat.dto.request.LocationDto parseLocation(String json) {
        if (!StringUtils.hasText(json)) return null;
        try {
            return objectMapper.readValue(json, ak.dev.nibras.app.chat.dto.request.LocationDto.class);
        } catch (Exception e) { return null; }
    }

    private ak.dev.nibras.app.chat.dto.request.ContactDto parseContact(String json) {
        if (!StringUtils.hasText(json)) return null;
        try {
            return objectMapper.readValue(json, ak.dev.nibras.app.chat.dto.request.ContactDto.class);
        } catch (Exception e) { return null; }
    }

    // ── Media ─────────────────────────────────────────────────────────────────

    public MediaRefResponse toMediaRef(MediaRef m) {
        if (m == null) return null;
        if (Boolean.TRUE.equals(m.getViewOnce())) {
            // BF1: a view-once file is never addressable from the message — not even its thumbnail.
            return new MediaRefResponse(m.getKind(), null, null, null, null, m.getMime(), m.getBytes(), m.getWidth(),
                    m.getHeight(), m.getDurationMs(), m.getWaveform(), null, m.getAltText(),
                    m.getAttachmentId(), null, Boolean.TRUE, null);
        }
        return new MediaRefResponse(
                m.getKind(),
                m.getStorageKey(),
                signed(resolveUrl(m.getUrl(), m.getStorageKey()), m.getStorageKey()),
                m.getThumbnailKey(),
                signed(resolveUrl(m.getThumbnailUrl(), m.getThumbnailKey()), m.getThumbnailKey()),
                m.getMime(),
                m.getBytes(),
                m.getWidth(),
                m.getHeight(),
                m.getDurationMs(),
                m.getWaveform(),
                m.getFileName(),
                m.getAltText(),
                m.getAttachmentId(),
                null,
                null,
                null);
    }

    /** CH1: with {@code nibras.chat.media.attachments.sign-message-urls} every media URL in a response is short-lived
     *  and signed (a pass-through unless media signing is live). The response is only ever built for a member. */
    private String signed(String url, String key) {
        if (url == null || key == null || !mediaProps.getAttachments().isSignMessageUrls()) return url;
        return signer.sign(url, key, mediaProps.getAttachments().getUrlTtlSeconds());
    }

    private List<MediaRefResponse> toMediaList(List<MediaRef> media) {
        if (media == null || media.isEmpty()) return List.of();
        List<MediaRefResponse> out = new ArrayList<>(media.size());
        for (MediaRef m : media) out.add(toMediaRef(m));
        return out;
    }

    private String resolveUrl(String url, String key) {
        if (StringUtils.hasText(url)) return url;
        if (StringUtils.hasText(key)) {
            try { return storageService.getPublicUrl(key); } catch (Exception ignored) { /* fall through */ }
        }
        return null;
    }

    // ── Messages ────────────────────────────────────────────────────────────────

    /** Per-message hydration extras (poll state); every field nullable. */
    public record MessageExtras(ak.dev.nibras.app.chat.dto.response.PollResponse poll) {
        public static final MessageExtras NONE = new MessageExtras(null);
    }

    public MessageResponse toMessage(MessageByConversationEntity e,
                                     Map<UUID, User> users,
                                     List<ReactionSummary> reactions,
                                     ReplyPreview replyTo) {
        return toMessage(e, users, reactions, replyTo, false, null, null);
    }

    public MessageResponse toMessage(MessageByConversationEntity e,
                                     Map<UUID, User> users,
                                     List<ReactionSummary> reactions,
                                     ReplyPreview replyTo,
                                     boolean starred) {
        return toMessage(e, users, reactions, replyTo, starred, null, null);
    }

    public MessageResponse toMessage(MessageByConversationEntity e,
                                     Map<UUID, User> users,
                                     List<ReactionSummary> reactions,
                                     ReplyPreview replyTo,
                                     boolean starred,
                                     MessageExtras extras) {
        return toMessage(e, users, reactions, replyTo, starred, extras, null);
    }

    /**
     * {@code viewerId} drives the moderation redaction: a message still held for
     * automated review is blanked exactly like a deleted one for everyone except
     * its own sender. Omitting the viewer redacts — the safe default for the
     * handful of call sites that map without a reader in hand.
     */
    public MessageResponse toMessage(MessageByConversationEntity e,
                                     Map<UUID, User> users,
                                     List<ReactionSummary> reactions,
                                     ReplyPreview replyTo,
                                     boolean starred,
                                     MessageExtras extras,
                                     UUID viewerId) {
        User sender = users == null ? null : users.get(e.getSenderId());
        MessageExtras x = extras == null ? MessageExtras.NONE : extras;
        boolean deleted = Boolean.TRUE.equals(e.getDeleted());
        // Redaction and the tombstone flag are separate on purpose: a held message
        // is not deleted, and telling the client it was would be a lie the sender
        // could see contradicted the moment it clears.
        boolean redacted = deleted
                || ChatModeration.hiddenFrom(e.getModerationStatus(), e.getSenderId(), viewerId);
        return new MessageResponse(
                e.getMessageId(),
                e.getConversationId(),
                e.getSenderId(),
                sender != null ? sender.getUsername() : null,
                sender != null ? sender.getFullName() : null,
                e.getType(),
                redacted ? null : e.getBody(),
                redacted ? List.of() : toMediaList(e.getMedia()),
                e.getReplyToId(),
                replyTo,
                e.getForwardedFrom(),
                e.getMentions(),
                reactions == null ? List.of() : reactions,
                e.getEditedAt(),
                deleted,
                e.getSystemEvent(),
                e.getCreatedAt(),
                starred,
                redacted ? null : x.poll(),
                redacted ? null : parseLocation(e.getLocation()),
                redacted ? null : parseContact(e.getContact()),
                e.getSystemParams(),
                redacted ? null : shareCard(e.getType(), e.getShare(), viewerId))
                .withLimited(!redacted && Boolean.TRUE.equals(e.getLimited()), viewerId != null && viewerId.equals(e.getSenderId()));
    }

    public MessageResponse toMessage(MessageByIdEntity e,
                                     Map<UUID, User> users,
                                     List<ReactionSummary> reactions,
                                     ReplyPreview replyTo) {
        return toMessage(e, users, reactions, replyTo, false, null, null);
    }

    public MessageResponse toMessage(MessageByIdEntity e,
                                     Map<UUID, User> users,
                                     List<ReactionSummary> reactions,
                                     ReplyPreview replyTo,
                                     boolean starred) {
        return toMessage(e, users, reactions, replyTo, starred, null, null);
    }

    public MessageResponse toMessage(MessageByIdEntity e,
                                     Map<UUID, User> users,
                                     List<ReactionSummary> reactions,
                                     ReplyPreview replyTo,
                                     boolean starred,
                                     MessageExtras extras) {
        return toMessage(e, users, reactions, replyTo, starred, extras, null);
    }

    /** See the {@link MessageByConversationEntity} overload for {@code viewerId}. */
    public MessageResponse toMessage(MessageByIdEntity e,
                                     Map<UUID, User> users,
                                     List<ReactionSummary> reactions,
                                     ReplyPreview replyTo,
                                     boolean starred,
                                     MessageExtras extras,
                                     UUID viewerId) {
        User sender = users == null ? null : users.get(e.getSenderId());
        MessageExtras x = extras == null ? MessageExtras.NONE : extras;
        boolean deleted = Boolean.TRUE.equals(e.getDeleted());
        boolean redacted = deleted
                || ChatModeration.hiddenFrom(e.getModerationStatus(), e.getSenderId(), viewerId);
        return new MessageResponse(
                e.getMessageId(),
                e.getConversationId(),
                e.getSenderId(),
                sender != null ? sender.getUsername() : null,
                sender != null ? sender.getFullName() : null,
                e.getType(),
                redacted ? null : e.getBody(),
                redacted ? List.of() : toMediaList(e.getMedia()),
                e.getReplyToId(),
                replyTo,
                e.getForwardedFrom(),
                e.getMentions(),
                reactions == null ? List.of() : reactions,
                e.getEditedAt(),
                deleted,
                e.getSystemEvent(),
                e.getCreatedAt(),
                starred,
                redacted ? null : x.poll(),
                redacted ? null : parseLocation(e.getLocation()),
                redacted ? null : parseContact(e.getContact()),
                e.getSystemParams(),
                redacted ? null : shareCard(e.getType(), e.getShare(), viewerId))
                .withLimited(!redacted && Boolean.TRUE.equals(e.getLimited()), viewerId != null && viewerId.equals(e.getSenderId()));
    }

    /**
     * Reply previews quote someone else's body into a third party's timeline, so
     * a held message's snippet is dropped for every reader including the quoted
     * sender — the preview lives in someone else's message, and there is no
     * viewer-vs-author distinction that makes it safe to render.
     */
    public ReplyPreview toReplyPreview(MessageByIdEntity e) {
        if (e == null) return null;
        boolean deleted = Boolean.TRUE.equals(e.getDeleted());
        // a limited source message is quoted blank, like a held one: the snippet would carry its text into somebody else's timeline
        boolean redacted = deleted || ChatModeration.held(e.getModerationStatus()) || Boolean.TRUE.equals(e.getLimited());
        return new ReplyPreview(
                e.getMessageId(),
                e.getSenderId(),
                e.getType(),
                redacted ? null : snippet(e.getBody(), e.getType()),
                deleted);
    }

    private String snippet(String body, String type) {
        if (StringUtils.hasText(body)) {
            return body.length() <= 100 ? body : body.substring(0, 99) + "…";
        }
        return switch (type == null ? "" : type) {
            case "IMAGE" -> "📷 Photo";
            case "VIDEO" -> "🎥 Video";
            case "VOICE" -> "🎤 Voice message";
            case "AUDIO" -> "🎵 Audio";
            case "GIF" -> "GIF";
            case "STICKER" -> "Sticker";
            case "POLL" -> "📊 Poll";
            case "FILE"  -> "📎 File";
            default -> "";
        };
    }

    // ── Conversation ────────────────────────────────────────────────────────────

    public ConversationResponse toConversation(Conversation c, ConversationMember me, ParticipantSummary peer) {
        return toConversation(c, me, peer, null, null);
    }

    /** {@code peerLastRead}/{@code peerLastDelivered} are the DM peer's receipt
     *  markers (for the ✓✓ / blue-tick), or {@code null} when the pair don't both
     *  share read receipts. */
    public ConversationResponse toConversation(Conversation c, ConversationMember me, ParticipantSummary peer,
                                               Long peerLastRead, Long peerLastDelivered) {
        return toConversation(c, me, peer, peerLastRead, peerLastDelivered, true);
    }

    /** {@code perViewer=false} builds the same actor-perspective DTO minus the
     *  cleared-view redaction below — for CONVERSATION_UPDATED payloads that fan
     *  out to EVERY member: one member's clear floor must not blank the row in
     *  everyone else's inbox. */
    public ConversationResponse toConversation(Conversation c, ConversationMember me, ParticipantSummary peer,
                                               Long peerLastRead, Long peerLastDelivered, boolean perViewer) {
        return toConversation(c, me, peer, peerLastRead, peerLastDelivered, perViewer, false);
    }

    /** {@code lastHiddenForMe}: the caller deleted the newest message for themselves ("delete for me"), looked up by
     *  the service. The row still shows that message, as deleted, and never its text. */
    public ConversationResponse toConversation(Conversation c, ConversationMember me, ParticipantSummary peer,
                                               Long peerLastRead, Long peerLastDelivered, boolean perViewer,
                                               boolean lastHiddenForMe) {
        boolean marked = me != null && me.isMarkedUnread();
        // The clear floor counts as read for the unread signal — clearing is NOT
        // reading (the marker itself stays put; see ConversationService.advanceClearFloor),
        // but nothing at or below the floor can be unread for this member either.
        boolean hasUnread = marked || (me != null && c.getLastMessageId() != null
                && c.getLastMessageId() > Math.max(me.getLastReadMessageId(), me.getClearedBeforeMessageId()));
        // A group's title/description is held for automated moderation exactly like
        // a message body. A group's members are added directly by its creator and
        // see the row in their inbox the instant it exists. Suppressing the title in the invite notification is not enough:
        // this list is where they would read it. Its author still sees their own text.
        boolean redactInfo = ChatModeration.held(c.getModerationStatus())
                && (me == null || !me.isOwner());
        // The caller cleared ("clear chat" / "delete for me") at or past the
        // newest message, so their view of the thread is empty — the row must not
        // quote a preview they can no longer open. `lastMessageAt` survives on
        // purpose: it only drives sort order, and blanking it would teleport a
        // freshly-cleared row to the bottom of the inbox. Per-viewer reads only —
        // never a broadcast payload (see the perViewer overload above).
        boolean clearedView = perViewer && me != null && me.getClearedBeforeMessageId() > 0
                && (c.getLastMessageId() == null
                    || c.getLastMessageId() <= me.getClearedBeforeMessageId());
        boolean hiddenForMe = perViewer && lastHiddenForMe && !clearedView && c.getLastMessageId() != null;
        return new ConversationResponse(
                c.getId(),
                c.getType().name(),
                redactInfo ? null : c.getTitle(),
                redactInfo ? null : c.getDescription(),
                c.getAvatarKey(),
                resolveUrl(null, c.getAvatarKey()),
                c.getOwnerId(),
                c.getMemberCount(),
                clearedView ? null : c.getLastMessageId(),
                c.getLastMessageAt(),
                clearedView ? null
                        : hiddenForMe && !c.isLastMessageDeleted() ? DELETED_PREVIEW : c.getLastMessagePreview(),
                c.getGroupSettings(),
                c.getDisappearingSeconds(),
                me != null ? me.getRole().name() : null,
                me != null ? me.getStatus().name() : null,
                me != null ? me.getLastReadMessageId() : 0L,
                me != null ? me.getLastDeliveredMessageId() : 0L,
                me != null ? me.getUnreadCount() : 0,
                hasUnread,
                marked,
                me != null ? me.getMutedUntil() : null,
                me != null && me.isPinned(),
                me != null && me.isArchived(),
                peer,
                peerLastRead,
                peerLastDelivered,
                c.getCreatedAt(),
                me != null && me.isMentionsOnly(),
                me != null ? Math.max(0, me.getMentionCount()) : 0,
                me != null && me.getMentionCount() > 0 ? me.getFirstMentionMessageId() : null,
                hasUnread && me != null && !clearedView
                        ? Math.max(me.getLastReadMessageId(), me.getClearedBeforeMessageId()) : null,
                clearedView ? null : c.getLastMessageSenderId(),
                !clearedView && c.isLastMessageDeleted(),
                hiddenForMe);
    }

    /** The server's one deleted-message preview (MessageService.DELETED_PREVIEW). */
    private static final String DELETED_PREVIEW = "Message deleted";

    // ── Members / requests / participants ────────────────────────────────────────

    public MemberResponse toMember(ConversationMember m, User u) {
        return new MemberResponse(
                m.getId().getUserId(),
                u != null ? u.getUsername() : null,
                u != null ? u.getFullName() : null,
                m.getRole().name(),
                m.getStatus().name(),
                m.getJoinedAt());
    }

    public MessageRequestResponse toMessageRequest(MessageRequest r, User requester) {
        return new MessageRequestResponse(
                r.getId(),
                r.getConversationId(),
                r.getRequesterId(),
                requester != null ? requester.getUsername() : null,
                requester != null ? requester.getFullName() : null,
                r.getStatus().name(),
                r.getFirstMessageId(),
                r.getMessageCount(),
                r.getCreatedAt());
    }

    public ParticipantSummary toParticipant(User u) {
        if (u == null) return null;
        return new ParticipantSummary(u.getId(), u.getUsername(), u.getFullName());
    }
}
