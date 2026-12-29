package ak.dev.nibras.app.notify;

import ak.dev.nibras.app.common.notification.NotificationDeepLinks;

import java.util.UUID;

/**
 * The route a notification opens (contract §0 grammar). It extends — never replaces — {@link NotificationDeepLinks},
 * which stays the source of the legacy {@code href}. Pure.
 */
public final class NotificationRoutes {

    private NotificationRoutes() {}

    public static String of(String kind, String resourceType, UUID resourceId) {
        if (kind != null) {
            switch (kind) {
                case "MESSAGE_REQUEST": return "/chat/requests";
                case "FOLLOW_REQUEST", "CONNECTION_REQUEST": return "/follow-requests";
                case "SECURITY_LOGIN", "ACCOUNT_WARNING": return "/settings/security";
                default: break;
            }
        }
        if (resourceId == null || resourceType == null) return null;
        return switch (resourceType) {
            case "Reel" -> "/reels/" + resourceId;
            case "Story" -> "/stories/" + resourceId;
            case "UploadJob" -> "/create/uploads/" + resourceId;
            case "Announcement" -> "/announcements/" + resourceId;
            default -> NotificationDeepLinks.deepLinkOf(resourceType, resourceId);
        };
    }

    /** The resource kind used by the text renderer ("your post" / "your comment" …). */
    public static String nounOf(String resourceType) {
        if (resourceType == null) return "other";
        return switch (resourceType) {
            case "Post" -> "post";
            case "Comment" -> "comment";
            case "Answer" -> "answer";
            case "Research" -> "research";
            case "Reel" -> "reel";
            case "Question" -> "question";
            case "Story" -> "story";
            default -> "other";
        };
    }

    /** The coarse target type of a row ({@code targetType} in the contract). */
    public static String targetTypeOf(String resourceType) {
        if (resourceType == null) return null;
        return switch (resourceType) {
            case "Post" -> "POST";
            case "Reel" -> "REEL";
            case "Story" -> "STORY";
            case "Comment" -> "COMMENT";
            case "Question" -> "QUESTION";
            case "Answer" -> "ANSWER";
            case "Research" -> "RESEARCH";
            case "User" -> "USER";
            case "Conversation" -> "CONVERSATION";
            case "UploadJob" -> "UPLOAD_JOB";
            default -> resourceType.toUpperCase();
        };
    }
}
