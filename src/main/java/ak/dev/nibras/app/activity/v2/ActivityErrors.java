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

    private ActivityErrors() {}

    public static AppException invalidCursor() {
        return new AppException("The cursor is not valid for this list. Reload the first page.",
                HttpStatus.BAD_REQUEST, INVALID_CURSOR);
    }

    public static AppException invalidRange(String why) {
        return new AppException(why, HttpStatus.BAD_REQUEST, INVALID_RANGE);
    }

    public static AppException notFound() {
        return new AppException("Not found.", HttpStatus.NOT_FOUND, NOT_FOUND);
    }
}
