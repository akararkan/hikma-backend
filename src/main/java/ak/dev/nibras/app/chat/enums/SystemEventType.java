package ak.dev.nibras.app.chat.enums;

/**
 * The concrete event carried by a {@link MessageType#SYSTEM} message. The client
 * renders these centred and non-interactive (e.g. "Aram added Sara").
 */
public enum SystemEventType {
    GROUP_CREATED,
    MEMBER_ADDED,
    MEMBER_LEFT,
    MEMBER_REMOVED,
    ROLE_CHANGED,
    TITLE_CHANGED,
    DESCRIPTION_CHANGED,
    AVATAR_CHANGED,
    DISAPPEARING_CHANGED,
    PINNED,
    OWNERSHIP_TRANSFERRED,
    // ── v2 (docs/chat/CHAT_GROUPS.md §system messages) ──
    MEMBER_JOINED,          // via invite link / accepted invitation / approved request
    MEMBER_BANNED,
    PERMISSIONS_CHANGED,    // permissions, slow mode, announcement mode, approval, history rule
    INVITE_LINK_RESET,
    UNPINNED,
    // ── BF1: group events and meeting points (docs/chat/CHAT_GROUPS.md §events) ──
    EVENT_CREATED,
    EVENT_UPDATED,
    EVENT_CANCELLED
}
