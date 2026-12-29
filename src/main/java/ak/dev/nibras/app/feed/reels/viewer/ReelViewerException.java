package ak.dev.nibras.app.feed.reels.viewer;

import ak.dev.nibras.app.common.exception.AppException;
import org.springframework.http.HttpStatus;

/** Typed Reels-viewer errors; the code is the stable contract (docs/feed/REELS_VIEWER.md §4). */
public class ReelViewerException extends AppException {

    public ReelViewerException(HttpStatus status, String code, String message) {
        super(message, status, code);
    }

    public static ReelViewerException unavailable() {
        return new ReelViewerException(HttpStatus.NOT_FOUND, "REEL_UNAVAILABLE", "This reel isn't available.");
    }

    public static ReelViewerException notOwner() {
        return new ReelViewerException(HttpStatus.FORBIDDEN, "NOT_REEL_OWNER", "Only the creator can do this.");
    }
}
