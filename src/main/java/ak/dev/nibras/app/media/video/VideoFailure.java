package ak.dev.nibras.app.media.video;

/**
 * A pipeline failure with a retry verdict (spec §10.4): {@code permanent} failures (bad input, rejected content) are
 * recorded as REJECTED and never retried; transient ones (storage hiccup, encoder timeout, worker crash) go back to the
 * retry queues and, once exhausted, to the dead-letter queue with this code as the reason.
 */
public class VideoFailure extends RuntimeException {

    private final String code;
    private final boolean permanent;

    public VideoFailure(String code, boolean permanent, String message, Throwable cause) {
        super(message, cause);
        this.code = code; this.permanent = permanent;
    }

    public static VideoFailure permanent(String code, String message) { return new VideoFailure(code, true, message, null); }
    public static VideoFailure transientFailure(String code, String message) { return new VideoFailure(code, false, message, null); }
    public static VideoFailure transientFailure(String code, String message, Throwable cause) { return new VideoFailure(code, false, message, cause); }

    public String code() { return code; }
    public boolean permanent() { return permanent; }

    /** The post was deleted (or the job cancelled) while encoding: stop quietly, clean up, nothing to retry. */
    public static final class Cancelled extends VideoFailure {
        public Cancelled() { super("CANCELLED", true, "The video was deleted or the job was cancelled.", null); }
    }
}
