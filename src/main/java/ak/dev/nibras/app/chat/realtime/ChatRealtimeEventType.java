package ak.dev.nibras.app.chat.realtime;

/**
 * Every event multiplexed over the single per-user chat SSE stream. The
 * {@link #wire()} value is the SSE {@code event:} name the browser subscribes to.
 * One stream carries all of a user's conversations; the client fans them out
 * locally by {@code conversationId}.
 */
public enum ChatRealtimeEventType {

    MESSAGE_NEW("message.new"),
    MESSAGE_EDITED("message.edited"),
    MESSAGE_DELETED("message.deleted"),
    /** Text moderation v2: a late check limited a delivered message. Payload {conversationId, messageId, limited:true}, never any text. */
    MESSAGE_UPDATED("message.updated"),
    MESSAGE_REACTION("message.reaction"),
    RECEIPT_READ("receipt.read"),
    RECEIPT_DELIVERED("receipt.delivered"),
    TYPING("typing"),
    PRESENCE("presence"),
    CONVERSATION_UPDATED("conversation.updated"),
    MEMBER_CHANGED("member.changed"),
    REQUEST_NEW("request.new"),
    /** CH1 (docs/chat/CHAT_MEDIA_LOCATION.md): an upload finished processing (sender only). */
    ATTACHMENT_READY("attachment.ready"),
    /** An upload ended FAILED or BLOCKED, or an attachment was deleted (sender only for the first two). */
    ATTACHMENT_UPDATED("attachment.updated"),
    /** The latest position of a live share, only to members with the map open. */
    LIVE_LOCATION_UPDATE("live_location.update"),
    LIVE_LOCATION_ENDED("live_location.ended"),
    /** A listener played a voice message (sender only; honours read-receipt settings). */
    VOICE_HEARD("voice.heard"),

    POLL_UPDATED("poll.updated"),
    // ── group chat v2 (docs/chat/CHAT_GROUPS.md §events). member.changed keeps firing too, for older clients. ──
    MEMBER_ADDED("member.added"),
    MEMBER_REMOVED("member.removed"),
    GROUP_UPDATED("group.updated"),
    JOIN_REQUEST("group.join_request"),
    INVITATION("group.invitation"),
    PIN_CHANGED("pin.changed"),
    // ── BF1 ──
    /** A recipient opened a view-once photo / voice message (sender only). payload: attachmentId, messageId, userId, allOpened. */
    VIEW_ONCE_OPENED("view_once.opened"),
    /** A group event / meeting point was created, changed, cancelled or someone answered. payload: change, event. */
    GROUP_EVENT("group.event"),
    /** An admin took a chat file down. payload: attachmentId, messageId. */
    ATTACHMENT_TAKEN_DOWN("attachment.taken_down");

    private final String wire;

    ChatRealtimeEventType(String wire) { this.wire = wire; }

    public String wire() { return wire; }
}
