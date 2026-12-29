package ak.dev.nibras.app.chat.dto.response;

import ak.dev.nibras.app.chat.dto.GroupSettings;

import java.time.LocalDateTime;
import java.util.UUID;

/** Conversation metadata + the caller's own member state, for the inbox and header. */
public record ConversationResponse(
        UUID id,
        String type,
        String title,
        String description,
        String avatarKey,
        String avatarUrl,
        UUID ownerId,
        int memberCount,
        Long lastMessageId,
        LocalDateTime lastMessageAt,
        String lastMessagePreview,
        GroupSettings groupSettings,
        /** Disappearing-messages timer in seconds; 0 = off. */
        int disappearingSeconds,
        // ── the caller's member state ──
        String myRole,
        String myStatus,
        long lastReadMessageId,
        long lastDeliveredMessageId,
        int unreadCount,
        // True when there are messages past my read marker, or I've marked the chat
        // unread. The ONLY unread signal for large groups where the exact count is
        // not maintained (approximate "new messages" dot).
        boolean hasUnread,
        boolean markedUnread,
        LocalDateTime mutedUntil,
        boolean pinned,
        boolean archived,
        // ── DIRECT only: the other participant + their receipt markers (null when
        //    the pair don't both share read receipts) ──
        ParticipantSummary peer,
        Long peerLastReadMessageId,
        Long peerLastDeliveredMessageId,
        LocalDateTime createdAt,
        // ── BF1 (additive): mentions and jump targets of the caller ──
        /** Muted except @mentions of me (and replies to me). */
        boolean mentionsOnly,
        /** Unread @mentions of me (groups; 0 elsewhere). */
        int unreadMentionCount,
        /** "Jump to my mention": the oldest unread message that mentions me, or null. */
        Long firstUnreadMentionMessageId,
        /** "Jump to first unread": load messages AFTER this id (= my read marker) — null when nothing is unread. */
        Long jumpToUnreadAfterMessageId,
        // ── 035 (additive): the newest message, even when it was deleted ──
        /** Who sent the newest message; null when unknown (older rows, system notes, held by moderation). */
        UUID lastMessageSenderId,
        /** The newest message was deleted for everyone ({@code lastMessagePreview} reads "Message deleted"). */
        boolean lastMessageDeleted,
        /** The caller deleted the newest message for themselves. Its text is never quoted: the preview then reads
         *  "Message deleted" too. Per-viewer reads only (false in broadcast payloads). */
        boolean lastMessageDeletedForMe
) {}
