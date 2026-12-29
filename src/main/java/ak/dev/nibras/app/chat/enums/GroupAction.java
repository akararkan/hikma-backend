package ak.dev.nibras.app.chat.enums;

/**
 * Every authority-gated action inside a GROUP. A single pure function
 * {@code can(actorRole, action, targetRole, settings)} resolves all of them so
 * role logic is never scattered across controllers.
 */
public enum GroupAction {
    SEND_MESSAGE,
    ADD_MEMBERS,
    REMOVE_MEMBER,
    PROMOTE_ADMIN,
    DEMOTE_ADMIN,
    RESTRICT_MEMBER,
    EDIT_INFO,          // name / avatar
    CHANGE_SETTINGS,
    PIN_MESSAGE,
    DELETE_ANY_MESSAGE,
    CREATE_INVITE,
    TRANSFER_OWNERSHIP,
    DELETE_GROUP,
    // ── v2 (docs/chat/CHAT_GROUPS.md §permissions) ──
    SEND_MEDIA,          // photos, video, voice, files, locations
    SEND_LINKS,
    CREATE_POLL,
    SHARE_INVITE_LINK,   // members may mint an additional invite link when the group allows it
    RESET_INVITE_LINK,   // revoke / rotate links
    BAN_MEMBER,
    APPROVE_JOIN,
    MENTION_EVERYONE,
    VIEW_AUDIT_LOG
}
