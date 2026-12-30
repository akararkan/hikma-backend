package ak.dev.nibras.app.activity.v2;

import ak.dev.nibras.app.common.exception.AppException;
import org.springframework.http.HttpStatus;

/**
 * The machine codes of the Your Activity v2 contract, in the app's {@code AppException} → {@code ApiErrorResponse}
 * format. Messages are fixed strings: the global handler logs them, and a log line must never carry a search term,
 * caption or comment text.
 */
public final class ActivityErrors {

    public static final String INVALID_CURSOR = "INVALID_CURSOR";
    public static final String INVALID_RANGE  = "INVALID_RANGE";
    public static final String NOT_FOUND      = "NOT_FOUND";
    public static final String TOO_MANY_IDS   = "TOO_MANY_IDS";
    public static final String INVALID_ID     = "INVALID_ID";

    private ActivityErrors() {}

    public static AppException invalidCursor() {
        return new AppException("The cursor is not valid for this list. Reload the first page.",
                HttpStatus.BAD_REQUEST, INVALID_CURSOR);
    }

    public static AppException invalidRange(String why) {
        return new AppException(why, HttpStatus.BAD_REQUEST, INVALID_RANGE);
    }

    /** Manage bulk calls: more than 100 ids in one request. */
    public static AppException tooManyIds(int max) {
        return new AppException("You can act on up to " + max + " items at a time.", HttpStatus.BAD_REQUEST, TOO_MANY_IDS);
    }

    /** Manage bulk calls: an empty list, or an id that is not a UUID. The message never echoes the value. */
    public static AppException invalidId(String why) {
        return new AppException(why, HttpStatus.BAD_REQUEST, INVALID_ID);
    }

    public static AppException notFound() {
        return new AppException("Not found.", HttpStatus.NOT_FOUND, NOT_FOUND);
    }
}
