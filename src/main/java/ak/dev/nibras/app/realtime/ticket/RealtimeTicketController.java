package ak.dev.nibras.app.realtime.ticket;

import ak.dev.nibras.app.user.entity.User;
import ak.dev.nibras.app.common.exception.UnauthorizedException;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/** {@code POST /api/v1/realtime/ticket} — a one-time, 30-second ticket for opening the realtime stream. */
@RestController
@RequestMapping("/api/v1/realtime")
public class RealtimeTicketController {

    private final RealtimeTicketService tickets;

    public RealtimeTicketController(RealtimeTicketService tickets) { this.tickets = tickets; }

    @PostMapping("/ticket")
    public ResponseEntity<Map<String, Object>> ticket(@AuthenticationPrincipal User user) {
        if (user == null || user.getId() == null) throw new UnauthorizedException("Sign in first");
        return ResponseEntity.ok(Map.of(
                "ticket", tickets.issue(user.getId()),
                "expiresInSeconds", RealtimeTicketService.TTL.toSeconds()));
    }
}
