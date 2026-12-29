package ak.dev.nibras.app.notify;

import ak.dev.nibras.app.common.exception.AppException;
import org.springframework.http.HttpStatus;

/** Stable error codes + English messages of the notifications / share / links APIs (localized by {@code NscErrorLocalizer}). */
public final class NscErrors {

    private NscErrors() {}

    public static final String FEATURE_DISABLED = "FEATURE_DISABLED";
    public static final String NOTIFICATION_BAD_CURSOR = "NOTIFICATION_BAD_CURSOR";
    public static final String NOTIFICATION_BAD_FILTER = "NOTIFICATION_BAD_FILTER";
    public static final String NOTIFICATION_CATEGORY_LOCKED = "NOTIFICATION_CATEGORY_LOCKED";
    public static final String NOTIFICATION_SETTINGS_INVALID = "NOTIFICATION_SETTINGS_INVALID";
    public static final String PUSH_DEVICE_RATE_LIMITED = "PUSH_DEVICE_RATE_LIMITED";
    public static final String SHARE_TOO_MANY_RECIPIENTS = "SHARE_TOO_MANY_RECIPIENTS";
    public static final String SHARE_NO_RECIPIENTS = "SHARE_NO_RECIPIENTS";
    public static final String SHARE_IDEMPOTENCY_KEY_REQUIRED = "SHARE_IDEMPOTENCY_KEY_REQUIRED";
    public static final String SHARE_NOT_ALLOWED = "SHARE_NOT_ALLOWED";
    public static final String SHARE_CONTENT_NOT_FOUND = "SHARE_CONTENT_NOT_FOUND";
    public static final String SHARE_RATE_LIMITED = "SHARE_RATE_LIMITED";
    public static final String SHARE_LINK_NOT_ALLOWED = "SHARE_LINK_NOT_ALLOWED";
    public static final String LINK_NOT_FOUND = "LINK_NOT_FOUND";
    public static final String LINK_REVOKED = "LINK_REVOKED";

    public static final String FEATURE_DISABLED_MSG = "This feature is turned off.";
    public static final String NOTIFICATION_BAD_CURSOR_MSG = "The page cursor is not valid.";
    public static final String NOTIFICATION_BAD_FILTER_MSG = "Unknown notification filter.";
    public static final String NOTIFICATION_CATEGORY_LOCKED_MSG = "Security notifications cannot be turned off.";
    public static final String NOTIFICATION_SETTINGS_INVALID_MSG = "The notification settings are not valid.";
    public static final String PUSH_DEVICE_RATE_LIMITED_MSG = "Too many device registrations. Try again in a minute.";
    public static final String SHARE_TOO_MANY_RECIPIENTS_MSG = "You can share with up to %d people at a time.";
    public static final String SHARE_NO_RECIPIENTS_MSG = "Choose at least one person or group.";
    public static final String SHARE_IDEMPOTENCY_KEY_REQUIRED_MSG = "An idempotency key is required.";
    public static final String SHARE_NOT_ALLOWED_MSG = "This can't be shared.";
    public static final String SHARE_CONTENT_NOT_FOUND_MSG = "This content isn't available.";
    public static final String SHARE_RATE_LIMITED_MSG = "You're sharing too fast. Try again in a moment.";
    public static final String SHARE_LINK_NOT_ALLOWED_MSG = "A link can't be created for this content.";
    public static final String LINK_NOT_FOUND_MSG = "This content isn't available.";
    public static final String LINK_REVOKED_MSG = "This link is no longer active.";

    public static AppException of(HttpStatus status, String code, String message) {
        return new AppException(message, status, code);
    }

    public static AppException badRequest(String code, String message) { return of(HttpStatus.BAD_REQUEST, code, message); }
}
