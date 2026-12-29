package ak.dev.nibras.app.chat.service;

import ak.dev.nibras.app.common.messages.ChatMessages;
import ak.dev.nibras.app.common.notification.NotificationKind;
import ak.dev.nibras.app.post.cassandra.service.CassandraNotificationService;
import ak.dev.nibras.app.post.cassandra.service.CassandraNotificationService.DeliverRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.util.UUID;

/**
 * Bridges chat events into the platform's existing notification pipeline
 * ({@link CassandraNotificationService}), which already handles self-suppression,
 * block filtering, per-group aggregation, the unread bell counter, and the
 * offline/email path. Chat kinds are in-app only ({@code emailEligible=false}) so
 * an active conversation never floods a mailbox.
 *
 * <p>{@code NEW_MESSAGE} coalesces per conversation via the {@code groupKey}, so a
 * burst of messages surfaces as a single "@alice and 3 others messaged you" row.</p>
 *
 * <p><b>Resource types / deep links:</b> DM and group kinds carry
 * {@code resourceType="Conversation"} (client opens {@code /chat/{id}}).</p>
 */
@Service
@RequiredArgsConstructor
public class ChatNotificationService {

    private final CassandraNotificationService notifications;

    /** New message → the recipient's bell (used for offline / backgrounded recipients). */
    public void notifyNewMessage(UUID recipientId, UUID senderId, UUID conversationId,
                                 String senderLabel, String preview) {
        notifications.deliverAsync(new DeliverRequest(
                recipientId,
                NotificationKind.NEW_MESSAGE,
                ChatMessages.NOTIF_NEW_MESSAGE_TITLE,
                truncate(senderLabel + ": " + (preview == null ? "" : preview), 160),
                senderId,
                "Conversation", conversationId,
                "NEW_MESSAGE:" + conversationId));
    }

    /** A stranger's first message landed as a request. */
    public void notifyMessageRequest(UUID recipientId, UUID requesterId, UUID conversationId,
                                     String requesterLabel) {
        notifications.deliverAsync(new DeliverRequest(
                recipientId,
                NotificationKind.MESSAGE_REQUEST,
                ChatMessages.NOTIF_MESSAGE_REQUEST_TITLE,
                ChatMessages.NOTIF_MESSAGE_REQUEST_BODY.formatted(requesterLabel),
                requesterId,
                "Conversation", conversationId,
                "MESSAGE_REQUEST:" + conversationId));
    }

    /** Someone added you to a group. */
    public void notifyAddedToGroup(UUID recipientId, UUID actorId, UUID conversationId,
                                   String groupTitle, String actorLabel) {
        notifications.deliverAsync(new DeliverRequest(
                recipientId,
                NotificationKind.ADDED_TO_GROUP,
                ChatMessages.NOTIF_ADDED_TO_GROUP_TITLE,
                actorLabel + " added you to " + (groupTitle == null ? "a group" : "\"" + groupTitle + "\""),
                actorId,
                "Conversation", conversationId,
                "ADDED_TO_GROUP:" + conversationId + ":" + recipientId));
    }

    /**
     * You were {@code @}-mentioned in a chat message. Fired by
     * {@code MessageService.dispatch} for mentioned members only — it cuts
     * through mute, presence and group-size gates (a ping's whole purpose),
     * and the mentioned member is excluded from the generic
     * {@code NEW_MESSAGE} bell so one message never
     * yields two rows. Non-aggregated: every mention is its own row.
     */
    public void notifyMessageMention(UUID recipientId, UUID senderId, UUID conversationId,
                                     String senderLabel, String preview) {
        String body = senderLabel + " mentioned you in a chat"
                + (StringUtils.hasText(preview) ? ": " + preview : "");
        notifications.deliverAsync(new DeliverRequest(
                recipientId,
                NotificationKind.MESSAGE_MENTION,
                ChatMessages.NOTIF_MENTIONED_TITLE,
                truncate(body, 160),
                senderId,
                "Conversation", conversationId,
                "MESSAGE_MENTION:" + conversationId + ":" + recipientId));
    }

    /*
     * Group governance bells (docs/chat/CHAT_GROUPS.md). They deliberately reuse the ADDED_TO_GROUP kind so no new
     * notification type has to be threaded through the email/category tables; the title tells them apart and the
     * deep link ("Conversation", id) opens the group (or the invitation list for an invitee who is not a member yet).
     */
    public void notifyGroupInvitation(UUID inviteeId, UUID inviterId, UUID conversationId, String groupTitle,
                                      String inviterLabel, boolean rejoin) {
        notifications.deliverAsync(new DeliverRequest(
                inviteeId, NotificationKind.ADDED_TO_GROUP,
                rejoin ? "Rejoin group?" : "Group invitation",
                truncate(inviterLabel + (rejoin ? " would like to add you back to " : " invited you to ")
                        + (groupTitle == null ? "a group" : "\"" + groupTitle + "\""), 160),
                inviterId, "Conversation", conversationId,
                "GROUP_INVITATION:" + conversationId + ":" + inviteeId));
    }

    public void notifyJoinRequest(UUID adminId, UUID requesterId, UUID conversationId, String groupTitle, String requesterLabel) {
        notifications.deliverAsync(new DeliverRequest(
                adminId, NotificationKind.ADDED_TO_GROUP, "Join request",
                truncate(requesterLabel + " wants to join " + (groupTitle == null ? "your group" : "\"" + groupTitle + "\""), 160),
                requesterId, "Conversation", conversationId,
                "GROUP_JOIN_REQUEST:" + conversationId + ":" + requesterId + ":" + adminId));
    }

    public void notifyJoinDecision(UUID requesterId, UUID deciderId, UUID conversationId, String groupTitle, boolean approved) {
        notifications.deliverAsync(new DeliverRequest(
                requesterId, NotificationKind.ADDED_TO_GROUP,
                approved ? "Request approved" : "Request declined",
                approved ? "You can now chat in " + (groupTitle == null ? "the group" : "\"" + groupTitle + "\"")
                         : "Your request to join " + (groupTitle == null ? "the group" : "\"" + groupTitle + "\"") + " was not approved",
                deciderId, "Conversation", conversationId,
                "GROUP_JOIN_DECISION:" + conversationId + ":" + requesterId));
    }

    private static String truncate(String s, int max) {
        if (s == null) return null;
        return s.length() <= max ? s : s.substring(0, max - 1) + "…";
    }
}
