package ak.dev.nibras.app.signup;

import java.util.UUID;

/** Published right after the account row was created (after the database statement finished). Listeners: contact-joined notifications, funnel stats. */
public record SignupCompletedEvent(UUID userId) {
}
