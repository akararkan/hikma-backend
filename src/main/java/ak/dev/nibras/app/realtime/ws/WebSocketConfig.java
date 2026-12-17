package ak.dev.nibras.app.realtime.ws;

import ak.dev.nibras.app.config.CorsOrigins;
import lombok.RequiredArgsConstructor;
import org.springframework.context.annotation.Configuration;
import org.springframework.messaging.simp.config.ChannelRegistration;
import org.springframework.messaging.simp.config.MessageBrokerRegistry;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.web.socket.config.annotation.EnableWebSocketMessageBroker;
import org.springframework.web.socket.config.annotation.StompEndpointRegistry;
import org.springframework.web.socket.config.annotation.WebSocketMessageBrokerConfigurer;

/**
 * WebSocket + STOMP transport.
 *
 * <pre>
 *   endpoint      ws(s)://host/ws
 *   client SEND   /app/chat.read        mark a conversation read (read receipts)
 *   client SUB    /user/queue/chat      conversation events (message.new, receipt.read, typing, …)
 *   client SUB    /user/queue/events    notifications and other account events
 *   client SUB    /user/queue/errors    errors from /app/** handlers
 * </pre>
 *
 * <p>Fan-out across nodes still rides Redis pub/sub: each node's Redis
 * subscriber hands events to the local STOMP sessions through
 * {@link StompPushService}, exactly like it does for the SSE streams, so the
 * two transports stay in sync and SSE remains available as a fallback.</p>
 */
@Configuration
@EnableWebSocketMessageBroker
@RequiredArgsConstructor
public class WebSocketConfig implements WebSocketMessageBrokerConfigurer {

    private final CorsOrigins corsOrigins;
    private final StompAuthChannelInterceptor authInterceptor;

    @Override
    public void registerStompEndpoints(StompEndpointRegistry registry) {
        registry.addEndpoint("/ws")
                .setAllowedOrigins(corsOrigins.allowedOrigins().toArray(String[]::new));
    }

    @Override
    public void configureMessageBroker(MessageBrokerRegistry registry) {
        ThreadPoolTaskScheduler heartbeat = new ThreadPoolTaskScheduler();
        heartbeat.setPoolSize(1);
        heartbeat.setThreadNamePrefix("ws-heartbeat-");
        heartbeat.initialize();

        registry.enableSimpleBroker("/queue")
                .setHeartbeatValue(new long[]{10_000, 10_000})
                .setTaskScheduler(heartbeat);
        registry.setApplicationDestinationPrefixes("/app");
        registry.setUserDestinationPrefix("/user");
    }

    @Override
    public void configureClientInboundChannel(ChannelRegistration registration) {
        registration.interceptors(authInterceptor);
    }
}
