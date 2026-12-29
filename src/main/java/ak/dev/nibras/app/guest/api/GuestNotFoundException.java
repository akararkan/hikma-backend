package ak.dev.nibras.app.guest.api;

/** Hidden, missing, malformed id, flag off: all the same answer. No message, no cause, no stack trace. */
public final class GuestNotFoundException extends RuntimeException {
    public GuestNotFoundException() { super("not found", null, false, false); }
}
