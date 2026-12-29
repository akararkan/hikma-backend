package ak.dev.nibras.app.appupdate;

/** The admin sent a policy that {@link AppVersions#parsePolicy} (or the database) refuses. {@code code} is the short code of the original ({@code min_above_latest}, ...). */
public class InvalidPolicyException extends RuntimeException {
    private final String code;

    public InvalidPolicyException(String code) {
        super("invalid policy: " + code);
        this.code = code;
    }

    public String code() {
        return code;
    }
}
