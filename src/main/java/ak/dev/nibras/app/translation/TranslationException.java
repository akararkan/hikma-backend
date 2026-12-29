package ak.dev.nibras.app.translation;

/** A provider failure with a stable code; the message never contains the translated text. */
public class TranslationException extends RuntimeException {

    private final String code;
    private final boolean retryable;

    public TranslationException(String code, String message, boolean retryable) {
        super(message);
        this.code = code;
        this.retryable = retryable;
    }

    public String code() { return code; }
    public boolean retryable() { return retryable; }
}
