package ak.dev.nibras.app.chat.voice;

/** A voice message that cannot be accepted. {@code code} is stable and machine-readable; the message is English. */
public class VoiceException extends RuntimeException {
    public static final String NOT_AUDIO   = "VOICE_NOT_AUDIO";
    public static final String TOO_SHORT   = "VOICE_TOO_SHORT";
    public static final String TOO_LONG    = "VOICE_TOO_LONG";
    public static final String UNREADABLE  = "VOICE_UNREADABLE";
    public static final String ENGINE_DOWN = "VOICE_ENGINE_UNAVAILABLE";

    private final String code;
    private final boolean permanent;

    public VoiceException(String code, String message, boolean permanent) {
        super(message);
        this.code = code;
        this.permanent = permanent;
    }

    public String code() { return code; }
    /** Permanent: the same bytes will fail again (FAILED/BLOCKED). Transient: worth a retry. */
    public boolean permanent() { return permanent; }
}
