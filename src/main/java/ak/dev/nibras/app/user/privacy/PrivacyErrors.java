package ak.dev.nibras.app.user.privacy;

import ak.dev.nibras.app.common.exception.AppException;
import org.springframework.http.HttpStatus;

import java.util.Map;

/** Error codes of docs/privacy/PRIVATE_ACCOUNTS.md §7. English messages here; {@link PrivacyErrorLocalizer} translates. */
public final class PrivacyErrors {

    private PrivacyErrors() { }

    public static final String ACCOUNT_PRIVATE = "ACCOUNT_PRIVATE";
    public static final String FOLLOW_REQUEST_NOT_FOUND = "FOLLOW_REQUEST_NOT_FOUND";
    public static final String FOLLOW_REQUEST_RATE_LIMITED = "FOLLOW_REQUEST_RATE_LIMITED";
    public static final String INVALID_ACCOUNT_PRIVACY = "INVALID_ACCOUNT_PRIVACY";
    public static final String LIST_OWNER_ONLY = "LIST_OWNER_ONLY";

    public static AppException accountPrivate() {
        return new AppException("This account is private.", HttpStatus.FORBIDDEN, ACCOUNT_PRIVATE,
                Map.of("i18nKey", "privacy.account_private"));
    }

    public static AppException requestNotFound() {
        return new AppException("There is no pending follow request from this person.", HttpStatus.NOT_FOUND,
                FOLLOW_REQUEST_NOT_FOUND, Map.of("i18nKey", "privacy.follow_request_not_found"));
    }

    public static AppException rateLimited(int perHour) {
        return new AppException("You've sent too many follow requests. Try again later.", HttpStatus.TOO_MANY_REQUESTS,
                FOLLOW_REQUEST_RATE_LIMITED, Map.of("i18nKey", "privacy.follow_request_rate_limited", "limitPerHour", perHour));
    }

    /** A personal activity list (saves; reactions by default) read by someone other than its owner. */
    public static AppException listOwnerOnly() {
        return new AppException("Only the account owner can see this list.", HttpStatus.FORBIDDEN, LIST_OWNER_ONLY,
                Map.of("i18nKey", "privacy.list_owner_only"));
    }

    public static AppException invalidPrivacy() {
        return new AppException("Account privacy must be PUBLIC or PRIVATE.", HttpStatus.BAD_REQUEST,
                INVALID_ACCOUNT_PRIVACY, Map.of("i18nKey", "privacy.invalid_account_privacy"));
    }
}
