package ak.dev.nibras.app.moderation.safety;

/** The scan could not finish now but may later (model down, source not ready). The listener re-queues with back-off; the item stays hidden / undecided meanwhile. */
public class SafetyRetryException extends RuntimeException {
    private final int retryAfterSeconds;

    public SafetyRetryException(String message, int retryAfterSeconds, Throwable cause) {
        super(message, cause);
        this.retryAfterSeconds = retryAfterSeconds;
    }

    public int retryAfterSeconds() { return retryAfterSeconds; }
}
