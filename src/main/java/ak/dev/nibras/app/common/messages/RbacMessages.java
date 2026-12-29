package ak.dev.nibras.app.common.messages;

/**
 * Error codes and messages of the content access policy (docs/security/RBAC.md).
 * The English text is the fallback; the localized variants live with the other server strings.
 */
public final class RbacMessages {

    private RbacMessages() {}

    public static final String CONTENT_EDIT_FORBIDDEN = "CONTENT_EDIT_FORBIDDEN";
    public static final String CONTENT_EDIT_FORBIDDEN_MSG =
            "Only the author can edit this. Administrators can remove content that breaks the rules, but not change it.";

    public static final String CONTENT_DELETE_FORBIDDEN = "CONTENT_DELETE_FORBIDDEN";
    public static final String CONTENT_DELETE_FORBIDDEN_MSG = "Only the author can delete this.";

    public static final String CONTENT_RESTORE_FORBIDDEN = "CONTENT_RESTORE_FORBIDDEN";
    public static final String CONTENT_RESTORE_FORBIDDEN_MSG = "Only the author can restore this.";

    public static final String CONTENT_PURGE_FORBIDDEN = "CONTENT_PURGE_FORBIDDEN";
    public static final String CONTENT_PURGE_FORBIDDEN_MSG = "Only the author can delete this for good.";

    /** The post is held, rejected or was taken down by a moderator: its author cannot change or remove it. */
    public static final String POST_LOCKED_BY_MODERATION = "POST_LOCKED_BY_MODERATION";
    public static final String POST_LOCKED_BY_MODERATION_MSG =
            "This post is under review or was removed by a moderator, so it cannot be changed or deleted.";

    public static final String MODERATION_ADMIN_ONLY = "MODERATION_ADMIN_ONLY";
    public static final String MODERATION_ADMIN_ONLY_MSG = "Only an administrator can take this action.";

    public static final String TAKEDOWN_REASON_REQUIRED = "TAKEDOWN_REASON_REQUIRED";
    public static final String TAKEDOWN_REASON_REQUIRED_MSG =
            "A reason is required when removing someone else's content (at least 5 characters).";

    public static final String ROLE_INVALID = "ROLE_INVALID";
    public static final String ROLE_INVALID_MSG = "The role must be USER or ADMIN.";

    public static final String LAST_ADMIN = "LAST_ADMIN";
    public static final String LAST_ADMIN_MSG = "The last administrator cannot be demoted or disabled.";

    public static final String IMPERSONATION_PRIVATE_BLOCKED = "IMPERSONATION_PRIVATE_BLOCKED";
    public static final String IMPERSONATION_PRIVATE_BLOCKED_MSG =
            "Private conversations cannot be viewed while viewing as a user.";
}
