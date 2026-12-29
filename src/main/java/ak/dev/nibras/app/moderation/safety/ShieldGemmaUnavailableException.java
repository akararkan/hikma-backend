package ak.dev.nibras.app.moderation.safety;

import ak.dev.nibras.app.moderation.client.InferenceUnavailableException;

/** ShieldGemma 2 is down, overloaded (503), refused the key, or its breaker is open. Retryable — never "clean". */
public class ShieldGemmaUnavailableException extends InferenceUnavailableException {
    private final int retryAfterSeconds;

    public ShieldGemmaUnavailableException(String message, int retryAfterSeconds) {
        super(message);
        this.retryAfterSeconds = retryAfterSeconds;
    }

    public ShieldGemmaUnavailableException(String message, Throwable cause) {
        super(message, cause);
        this.retryAfterSeconds = 0;
    }

    /** From {@code Retry-After}, 0 when the service gave none. */
    public int retryAfterSeconds() { return retryAfterSeconds; }
}
