package ak.dev.nibras.app.signup;

/**
 * Delivery of a sign-up code to a phone number (SMS, WhatsApp or voice). Assumption A5: no provider is wired yet, so the default
 * implementation sends nothing and says so. A real sender is a bean that implements this interface (and is {@code @Primary}).
 *
 * <p>Implementations must never log the number or the code.</p>
 */
public interface SignupCodeSender {

    /** @return true when the provider accepted the message. */
    boolean send(String e164, String code);
}
