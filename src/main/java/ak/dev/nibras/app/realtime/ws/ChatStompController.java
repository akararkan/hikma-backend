package ak.dev.nibras.app.realtime.ws;

import ak.dev.nibras.app.chat.service.ConversationService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.PositiveOrZero;
import lombok.RequiredArgsConstructor;
import org.springframework.messaging.handler.annotation.MessageExceptionHandler;
import org.springframework.messaging.handler.annotation.MessageMapping;
import org.springframework.messaging.handler.annotation.Payload;
import org.springframework.messaging.simp.annotation.SendToUser;
import org.springframework.stereotype.Controller;
import org.springframework.validation.annotation.Validated;

import java.security.Principal;
import java.util.Map;
import java.util.UUID;

/**
 * Client → server STOMP handlers. They delegate to the very same services the
 * REST controllers use, so membership checks, privacy rules (read-receipt
 * opt-out, restricted threads) and broadcasting behave identically.
 */
@Controller
@Validated
@RequiredArgsConstructor
public class ChatStompController {

    private final ConversationService conversationService;

    /** {@code SEND /app/chat.read} — advance the caller's read marker (blue ticks). */
    @MessageMapping("/chat.read")
    public void read(@Valid @Payload ReadMarker marker, Principal principal) {
        conversationService.markRead(marker.conversationId(), userId(principal), marker.lastReadMessageId());
    }

    @MessageExceptionHandler
    @SendToUser("/queue/errors")
    public Map<String, String> onError(Exception ex) {
        return Map.of("error", ex.getClass().getSimpleName(), "message", String.valueOf(ex.getMessage()));
    }

    private static UUID userId(Principal principal) {
        if (principal instanceof WsUserPrincipal p) return p.userId();
        throw new IllegalStateException("Not authenticated");
    }

    public record ReadMarker(@NotNull UUID conversationId, @PositiveOrZero long lastReadMessageId) { }
}
