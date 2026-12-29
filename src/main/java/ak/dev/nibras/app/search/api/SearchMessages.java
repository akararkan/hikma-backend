package ak.dev.nibras.app.search.api;

import ak.dev.nibras.app.common.exception.AppException;
import org.springframework.http.HttpStatus;

/** Error codes and English messages of the search module; clients localize by code (i18n keys in docs/search/TAG_SEARCH.md). */
public final class SearchMessages {

    private SearchMessages() { }

    public static final String QUERY_EMPTY = "SEARCH_QUERY_EMPTY";
    public static final String TYPE_UNSUPPORTED = "SEARCH_TYPE_UNSUPPORTED";
    public static final String RATE_LIMITED = "SEARCH_RATE_LIMITED";
    public static final String DISABLED = "SEARCH_DISABLED";
    public static final String TAG_NOT_FOUND = "TAG_NOT_FOUND";
    public static final String DEPTH_EXCEEDED = "SEARCH_PAGE_DEPTH_EXCEEDED";
    public static final String BAD_FEEDBACK = "SEARCH_FEEDBACK_INVALID";

    public static AppException bad(String code, String msg) { return new AppException(msg, HttpStatus.BAD_REQUEST, code); }
    public static AppException tooMany() { return new AppException("Too many searches. Please wait a moment.", HttpStatus.TOO_MANY_REQUESTS, RATE_LIMITED); }
    public static AppException disabled() { return new AppException("Search is temporarily unavailable.", HttpStatus.SERVICE_UNAVAILABLE, DISABLED); }
    public static AppException notFound() { return new AppException("Tag not found.", HttpStatus.NOT_FOUND, TAG_NOT_FOUND); }

    /**
     * Member-only endpoints (history, settings, tag follow) answer 401 {@code AUTH_REQUIRED} for anonymous callers — the
     * filter chain is permissive by design (optional-auth endpoints), so the controller is the place that must say no.
     * Never a NullPointerException → 500.
     */
    public static java.util.UUID requireUser(ak.dev.nibras.app.user.entity.User viewer) {
        if (viewer == null || viewer.getId() == null) {
            throw new ak.dev.nibras.app.common.exception.UnauthorizedException(
                    "Please sign in to continue.", ak.dev.nibras.app.common.messages.AuthMessages.AUTH_REQUIRED);
        }
        return viewer.getId();
    }
}
