package ak.dev.nibras.app.realtime.ws;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.stereotype.Service;

import java.util.Map;
import java.util.UUID;

/**
 * Pushes realtime events to a user's STOMP sessions. A user with several tabs
 * or devices receives the event on each of them; a user with no open session
 * is a silent no-op (they catch up through REST / SSE / push notifications).
 *
 * <p>Every frame is the envelope {@code {"event": "<name>", "data": {...}}} —
 * the same shape the SSE streams use.</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class StompPushService {

    public static final String CHAT_QUEUE   = "/queue/chat";
    public static final String EVENTS_QUEUE = "/queue/events";

    private final SimpMessagingTemplate template;

    public void pushChat(UUID userId, String event, Object data) {
        send(userId, CHAT_QUEUE, event, data);
    }

    public void pushEvent(UUID userId, String event, Object data) {
        send(userId, EVENTS_QUEUE, event, data);
    }

    private void send(UUID userId, String queue, String event, Object data) {
        try {
            template.convertAndSendToUser(userId.toString(), queue,
                    Map.of("event", event, "data", data == null ? Map.of() : data));
        } catch (Exception ex) {
            log.warn("[WS] push {} to user={} failed: {}", event, userId, ex.getMessage());
        }
    }
}
