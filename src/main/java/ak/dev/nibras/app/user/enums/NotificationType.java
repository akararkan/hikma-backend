package ak.dev.nibras.app.user.enums;

public enum NotificationType {
    NEW_FOLLOWER,
    UNFOLLOWED,
    BLOCKED,
    UNBLOCKED,
    RESTRICTED,
    CONNECTION_REQUEST,
    CONNECTION_ACCEPTED,
    /** Someone asked to follow your private account (docs/privacy/PRIVATE_ACCOUNTS.md §6). */
    FOLLOW_REQUEST,
    /** Your follow request was approved. */
    FOLLOW_REQUEST_APPROVED,
    PUBLICATION_LIKED,
    PUBLICATION_COMMENTED,
    PUBLICATION_COMMENT_REACTED, // someone reacted to your comment on a research
    PUBLICATION_CITED,
    RESEARCH_CONTRIBUTOR_ADDED,  // a researcher added you as a contributor on their paper
    SYSTEM_MESSAGE,

    // ── Post: lifecycle ──────────────────────────────────────
    POST_NEW,             // someone you follow published a post

    // ── Post: social interactions ────────────────────────────
    POST_REACTED,         // someone reacted to your post
    POST_COMMENTED,       // someone commented on your post
    POST_COMMENT_REPLIED, // someone replied to your comment
    POST_MENTIONED,       // legacy — superseded by USER_MENTIONED
    USER_MENTIONED,       // someone mentioned you anywhere (post / comment / research / answer)
    POST_COMMENT_REACTED, // someone reacted to your comment
    POST_SHARED,          // someone shared your post

    // ── Q&A ─────────────────────────────────────────────────
    QUESTION_NEW,
    QUESTION_ANSWERED,
    ANSWER_REPLIED,
    ANSWER_REACTED,
    ANSWER_ACCEPTED,

    // ── Story ────────────────────────────────────────────────
    STORY_PUBLISHED,      // someone you follow posted a new story
    STORY_REACTED,        // someone reacted to your story
    STORY_REPLIED,        // someone replied to your story
    SOUND_APPROVED,       // your uploaded sound was approved
    SOUND_REJECTED,       // your uploaded sound was rejected by moderation

    // ── Chat / Messaging ─────────────────────────────────────
    NEW_MESSAGE,          // a new message for an offline recipient
    MESSAGE_REQUEST,      // a stranger's first message (Requests inbox)
    ADDED_TO_GROUP,       // someone added you to a group
    MESSAGE_MENTION,      // you were @-mentioned in a chat message

    // ── System ───────────────────────────────────────────────
    SYSTEM_ANNOUNCEMENT,
    ACCOUNT_WARNING,

    // ── Trending digest (X-style daily push) ─────────────────
    TRENDING_DIGEST,

    // ── Admin / ops (staff recipients only) ──────────────────
    ADMIN_ANOMALY,        // nightly KPI anomaly scan flagged a metric

    // ── Notifications v2 ─────────────────────────────────────
    SHARE_RECEIVED,       // someone sent you a post / reel / profile in a chat
    CONTENT_PUBLISHED,    // your upload finished and is live
    CONTENT_REVIEW,       // your upload is under review / not approved
    SECURITY_LOGIN        // new sign-in / password change
}
