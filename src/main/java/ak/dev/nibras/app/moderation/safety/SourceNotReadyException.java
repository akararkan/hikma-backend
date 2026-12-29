package ak.dev.nibras.app.moderation.safety;

/** The asset's bytes are not available (yet) — e.g. a video ladder still processing. Retryable; the item stays as it is. */
public class SourceNotReadyException extends RuntimeException {
    public SourceNotReadyException(String message) { super(message); }
}
