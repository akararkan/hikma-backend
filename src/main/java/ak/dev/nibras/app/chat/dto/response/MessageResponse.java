package ak.dev.nibras.app.chat.dto.response;

import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/** A single message rendered for the client. */
public record MessageResponse(
        long messageId,
        UUID conversationId,
        UUID senderId,
        String senderUsername,
        String senderFullName,
        String type,
        String body,
        List<MediaRefResponse> media,
        Long replyToId,
        ReplyPreview replyTo,
        UUID forwardedFrom,
        Set<UUID> mentions,
        List<ReactionSummary> reactions,
        Instant editedAt,
        boolean deleted,
        String systemEvent,
        Instant createdAt,
        /** Viewer-relative: has the caller starred/bookmarked this message. */
        boolean starred,
        /** Poll payload + live results for {@code POLL} messages. */
        PollResponse poll,
        /** Geo payload for {@code LOCATION} messages. */
        ak.dev.nibras.app.chat.dto.request.LocationDto location,
        /** Contact card for {@code CONTACT} messages. */
        ak.dev.nibras.app.chat.dto.request.ContactDto contact,
        /** SYSTEM messages only: JSON {"k":"i18n.key","p":{...}} so the client can localize (null otherwise). */
        String systemParams,
        /** SHARE messages only: the card, evaluated for the viewer at read time (null otherwise). */
        ShareCardResponse share,
        /** Per-conversation number (docs/chat/BRIEF.md §15): set once the message is visible; null for messages
         *  sent before numbering existed and for a message still held by moderation. Additive. */
        Long seq
) {
    /** Source-compatible constructor for call sites that predate {@code seq}. */
    public MessageResponse(long messageId, UUID conversationId, UUID senderId, String senderUsername,
                           String senderFullName, String type, String body, List<MediaRefResponse> media,
                           Long replyToId, ReplyPreview replyTo, UUID forwardedFrom, Set<UUID> mentions,
                           List<ReactionSummary> reactions, Instant editedAt, boolean deleted, String systemEvent,
                           Instant createdAt, boolean starred, PollResponse poll,
                           ak.dev.nibras.app.chat.dto.request.LocationDto location,
                           ak.dev.nibras.app.chat.dto.request.ContactDto contact, String systemParams,
                           ShareCardResponse share) {
        this(messageId, conversationId, senderId, senderUsername, senderFullName, type, body, media, replyToId,
                replyTo, forwardedFrom, mentions, reactions, editedAt, deleted, systemEvent, createdAt, starred,
                poll, location, contact, systemParams, share, null);
    }

    /** The same message with its number. */
    public MessageResponse withSeq(Long s) {
        if (java.util.Objects.equals(s, seq)) return this;
        return new MessageResponse(messageId, conversationId, senderId, senderUsername, senderFullName, type, body,
                media, replyToId, replyTo, forwardedFrom, mentions, reactions, editedAt, deleted, systemEvent,
                createdAt, starred, poll, location, contact, systemParams, share, s);
    }

    /** Source-compatible constructor for call sites that predate {@code share}. */
    public MessageResponse(long messageId, UUID conversationId, UUID senderId, String senderUsername,
                           String senderFullName, String type, String body, List<MediaRefResponse> media,
                           Long replyToId, ReplyPreview replyTo, UUID forwardedFrom, Set<UUID> mentions,
                           List<ReactionSummary> reactions, Instant editedAt, boolean deleted, String systemEvent,
                           Instant createdAt, boolean starred, PollResponse poll,
                           ak.dev.nibras.app.chat.dto.request.LocationDto location,
                           ak.dev.nibras.app.chat.dto.request.ContactDto contact, String systemParams) {
        this(messageId, conversationId, senderId, senderUsername, senderFullName, type, body, media, replyToId,
                replyTo, forwardedFrom, mentions, reactions, editedAt, deleted, systemEvent, createdAt, starred,
                poll, location, contact, systemParams, null, null);
    }

    /** Source-compatible constructor for call sites that predate {@code systemParams}. */
    public MessageResponse(long messageId, UUID conversationId, UUID senderId, String senderUsername,
                           String senderFullName, String type, String body, List<MediaRefResponse> media,
                           Long replyToId, ReplyPreview replyTo, UUID forwardedFrom, Set<UUID> mentions,
                           List<ReactionSummary> reactions, Instant editedAt, boolean deleted, String systemEvent,
                           Instant createdAt, boolean starred, PollResponse poll,
                           ak.dev.nibras.app.chat.dto.request.LocationDto location,
                           ak.dev.nibras.app.chat.dto.request.ContactDto contact) {
        this(messageId, conversationId, senderId, senderUsername, senderFullName, type, body, media, replyToId,
                replyTo, forwardedFrom, mentions, reactions, editedAt, deleted, systemEvent, createdAt, starred,
                poll, location, contact, null, null, null);
    }
}
