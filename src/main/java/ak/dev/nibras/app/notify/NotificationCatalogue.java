package ak.dev.nibras.app.notify;

import java.util.EnumSet;
import java.util.Set;

/**
 * The editable notification catalogue (brief §3.2). One row per type key: priority, settings category, push default and
 * the inbox filter tabs it appears under. Product edits THIS file (and {@code docs/notifications/CATALOGUE.md}).
 *
 * <p>The platform's own event names ({@code NotificationKind} / {@code NotificationType}) are mapped onto these rows by
 * {@link #forKind(String)}; nothing about the old enums changes.</p>
 */
public enum NotificationCatalogue {

    //            key                    prio          category                              filters
    CHAT_MESSAGE("chat.message",         Priority.P0, NotificationSettingsCategory.MESSAGES,    Filter.NONE),
    CHAT_GROUP_MESSAGE("chat.group_message", Priority.P0, NotificationSettingsCategory.MESSAGES, Filter.NONE),
    CHAT_MENTION("chat.mention",         Priority.P0, NotificationSettingsCategory.MESSAGES,    Filter.INTERACTIONS),
    CHAT_REQUEST("chat.request",         Priority.P1, NotificationSettingsCategory.MESSAGES,    Filter.NONE),
    SOCIAL_COMMENT("social.comment",     Priority.P1, NotificationSettingsCategory.COMMENTS,    Filter.INTERACTIONS),
    SOCIAL_REPLY("social.reply",         Priority.P1, NotificationSettingsCategory.COMMENTS,    Filter.INTERACTIONS),
    SOCIAL_MENTION("social.mention",     Priority.P1, NotificationSettingsCategory.MENTIONS,    Filter.INTERACTIONS),
    SOCIAL_LIKE("social.like",           Priority.P2, NotificationSettingsCategory.LIKES,       Filter.INTERACTIONS),
    SOCIAL_FOLLOW("social.follow",       Priority.P1, NotificationSettingsCategory.FOLLOWERS,   Filter.FOLLOWERS),
    SOCIAL_FOLLOW_REQUEST("social.follow_request", Priority.P1, NotificationSettingsCategory.FOLLOWERS, Filter.FOLLOWERS),
    SOCIAL_FOLLOW_ACCEPTED("social.follow_accepted", Priority.P1, NotificationSettingsCategory.FOLLOWERS, Filter.FOLLOWERS),
    SOCIAL_TAG("social.tag",             Priority.P1, NotificationSettingsCategory.MENTIONS,    Filter.INTERACTIONS),
    STORY_REACTION("story.reaction",     Priority.P1, NotificationSettingsCategory.STORIES,     Filter.INTERACTIONS),
    STORY_MENTION("story.mention",       Priority.P1, NotificationSettingsCategory.MENTIONS,    Filter.INTERACTIONS),
    SHARE_RECEIVED("share.received",     Priority.P1, NotificationSettingsCategory.SHARES,      Filter.SHARES),
    CONTENT_PUBLISHED("content.published", Priority.P1, NotificationSettingsCategory.UPLOADS,   Filter.UPLOADS),
    CONTENT_REVIEW("content.review",     Priority.P0, NotificationSettingsCategory.UPLOADS,     Filter.UPLOADS),
    FRIEND_ACTIVITY("friend.activity",   Priority.P3, NotificationSettingsCategory.SUGGESTIONS, Filter.NONE),
    SECURITY_LOGIN("security.login",     Priority.P0, NotificationSettingsCategory.SECURITY,    Filter.NONE),
    SYSTEM_ANNOUNCEMENT("system.announcement", Priority.P3, NotificationSettingsCategory.SUGGESTIONS, Filter.NONE),
    /** Legacy kinds that have no row in the brief (sound outcomes, group adds, answers…): shown in the inbox, never aggregated. */
    OTHER("other",                       Priority.P1, NotificationSettingsCategory.UPLOADS,     Filter.NONE);

    public enum Priority { P0, P1, P2, P3 }

    /** Inbox filter tabs (the {@code filter} query parameter). */
    public enum Filter { ALL, INTERACTIONS, FOLLOWERS, SHARES, UPLOADS, NONE }

    private final String key;
    private final Priority priority;
    private final NotificationSettingsCategory category;
    private final Filter filter;

    NotificationCatalogue(String key, Priority priority, NotificationSettingsCategory category, Filter filter) {
        this.key = key;
        this.priority = priority;
        this.category = category;
        this.filter = filter;
    }

    public String key()                                  { return key; }
    public Priority priority()                           { return priority; }
    public NotificationSettingsCategory category()       { return category; }
    public Filter filter()                               { return filter; }
    /** Per-type default for the push switch comes from its category. */
    public boolean defaultPush()                         { return category.defaultPush(); }
    public boolean matches(Filter f)                     { return f == null || f == Filter.ALL || filter == f; }
    /** P0 messages/security are exempt from caps, cool-downs and quiet-hours holds. */
    public boolean exemptFromCaps()                      { return priority == Priority.P0; }

    /**
     * Map a platform event name ({@code NotificationKind#name()} / {@code NotificationType#name()}) onto its catalogue
     * row. {@code groupConversation} distinguishes {@code chat.group_message} from {@code chat.message}.
     */
    public static NotificationCatalogue forKind(String kind, boolean groupConversation) {
        if (kind == null) return OTHER;
        return switch (kind) {
            case "NEW_MESSAGE" -> groupConversation ? CHAT_GROUP_MESSAGE : CHAT_MESSAGE;
            case "MESSAGE_MENTION" -> CHAT_MENTION;
            case "MESSAGE_REQUEST" -> CHAT_REQUEST;
            case "POST_COMMENTED", "PUBLICATION_COMMENTED" -> SOCIAL_COMMENT;
            case "POST_COMMENT_REPLIED", "ANSWER_REPLIED" -> SOCIAL_REPLY;
            case "USER_MENTIONED", "POST_MENTIONED" -> SOCIAL_MENTION;
            case "POST_REACTED", "POST_COMMENT_REACTED", "ANSWER_REACTED", "PUBLICATION_LIKED",
                 "PUBLICATION_COMMENT_REACTED" -> SOCIAL_LIKE;
            case "NEW_FOLLOWER", "CONNECTION_ACCEPTED" -> SOCIAL_FOLLOW;
            case "FOLLOW_REQUEST", "CONNECTION_REQUEST" -> SOCIAL_FOLLOW_REQUEST;
            case "FOLLOW_REQUEST_APPROVED" -> SOCIAL_FOLLOW_ACCEPTED;
            case "STORY_REACTED", "STORY_REPLIED" -> STORY_REACTION;
            case "SHARE_RECEIVED", "POST_SHARED" -> SHARE_RECEIVED;
            case "CONTENT_PUBLISHED" -> CONTENT_PUBLISHED;
            case "CONTENT_REVIEW" -> CONTENT_REVIEW;
            case "POST_NEW", "STORY_PUBLISHED", "QUESTION_NEW", "TRENDING_DIGEST" -> FRIEND_ACTIVITY;
            case "ACCOUNT_WARNING", "SECURITY_LOGIN", "SECURITY_ALERT", "LOGIN_ALERT" -> SECURITY_LOGIN;
            case "SYSTEM_ANNOUNCEMENT", "SYSTEM_MESSAGE" -> SYSTEM_ANNOUNCEMENT;
            default -> OTHER;
        };
    }

    public static NotificationCatalogue forKind(String kind) { return forKind(kind, false); }

    /** Types that may be folded into one inbox row (brief §3.4). Everything else is one row per event. */
    public boolean aggregable() {
        return this == SOCIAL_LIKE || this == SOCIAL_FOLLOW || this == SOCIAL_COMMENT || this == SOCIAL_REPLY
                || this == STORY_REACTION || this == SHARE_RECEIVED || this == CHAT_MESSAGE || this == CHAT_GROUP_MESSAGE;
    }

    /** Catalogue types (as kinds) that belong to an inbox tab; used to filter Cassandra pages in memory. */
    public static Set<NotificationCatalogue> inFilter(Filter f) {
        EnumSet<NotificationCatalogue> out = EnumSet.noneOf(NotificationCatalogue.class);
        for (NotificationCatalogue c : values()) if (c.matches(f)) out.add(c);
        return out;
    }
}
