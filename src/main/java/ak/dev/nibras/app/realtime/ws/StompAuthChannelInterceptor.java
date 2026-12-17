package ak.dev.nibras.app.realtime.ws;

import ak.dev.nibras.app.security.jwt.JwtTokenProvider;
import ak.dev.nibras.app.security.session.SessionDenylist;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.lang.NonNull;
import org.springframework.messaging.Message;
import org.springframework.messaging.MessageChannel;
import org.springframework.messaging.MessagingException;
import org.springframework.messaging.simp.stomp.StompCommand;
import org.springframework.messaging.simp.stomp.StompHeaderAccessor;
import org.springframework.messaging.support.ChannelInterceptor;
import org.springframework.messaging.support.MessageHeaderAccessor;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.stereotype.Component;

import java.util.UUID;

/**
 * Authenticates the STOMP session on the {@code CONNECT} frame.
 *
 * <p>Browsers cannot set an {@code Authorization} header on the WebSocket
 * handshake, so the access token travels in the STOMP CONNECT frame's native
 * {@code Authorization: Bearer <jwt>} header instead. The same rules as the
 * REST filter apply: only {@code ACCESS} tokens, never a revoked session, never
 * a disabled account. Impersonation tokens are read-only and therefore refused
 * on a bidirectional channel.</p>
 *
 * <p>After connect, subscriptions are restricted to the caller's private
 * {@code /user/queue/**} destinations — there is no way to subscribe to
 * another user's traffic or to a shared topic.</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class StompAuthChannelInterceptor implements ChannelInterceptor {

    private static final String BEARER = "Bearer ";

    private final JwtTokenProvider jwt;
    private final SessionDenylist sessionDenylist;
    private final UserDetailsService userDetailsService;

    @Override
    public Message<?> preSend(@NonNull Message<?> message, @NonNull MessageChannel channel) {
        StompHeaderAccessor acc = MessageHeaderAccessor.getAccessor(message, StompHeaderAccessor.class);
        if (acc == null || acc.getCommand() == null) return message;

        StompCommand cmd = acc.getCommand();
        if (StompCommand.CONNECT.equals(cmd)) {
            acc.setUser(authenticate(acc.getFirstNativeHeader("Authorization")));
        } else if (StompCommand.SUBSCRIBE.equals(cmd)) {
            String dest = acc.getDestination();
            if (acc.getUser() == null || dest == null || !dest.startsWith("/user/queue/")) {
                log.debug("[WS] refused SUBSCRIBE to '{}'", dest);
                throw new MessagingException("Subscriptions are limited to /user/queue/**");
            }
        } else if (StompCommand.SEND.equals(cmd) && acc.getUser() == null) {
            throw new MessagingException("Not authenticated");
        }
        return message;
    }

    private WsUserPrincipal authenticate(String header) {
        if (header == null || !header.startsWith(BEARER)) {
            throw new BadCredentialsException("Missing bearer token");
        }
        String token = header.substring(BEARER.length()).trim();
        if (!jwt.validateToken(token) || !"ACCESS".equals(jwt.getTokenType(token))) {
            throw new BadCredentialsException("Invalid or expired access token");
        }
        UUID sid = jwt.getSidFromToken(token);
        if (sid != null && sessionDenylist.isDenied(sid)) {
            throw new BadCredentialsException("Session revoked");
        }
        UserDetails user = userDetailsService.loadUserByUsername(jwt.getEmailFromToken(token));
        if (!user.isEnabled()) {
            throw new BadCredentialsException("Account disabled");
        }
        return new WsUserPrincipal(jwt.getUserIdFromToken(token));
    }
}
