package ak.dev.nibras.app.realtime.ws;

import java.security.Principal;
import java.util.UUID;

/**
 * The authenticated identity of a STOMP session. {@link #getName()} is the
 * user id — that is the key Spring's user-destination support routes
 * {@code /user/queue/**} messages by.
 */
public record WsUserPrincipal(UUID userId) implements Principal {

    @Override
    public String getName() {
        return userId.toString();
    }
}
