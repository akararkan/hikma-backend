package ak.dev.nibras.app.chat.extras;

import ak.dev.nibras.app.chat.dto.response.ConversationResponse;
import ak.dev.nibras.app.chat.dto.response.DraftResponse;
import ak.dev.nibras.app.chat.dto.response.ScheduledMessageResponse;
import ak.dev.nibras.app.chat.service.ChatDraftService;
import ak.dev.nibras.app.chat.service.ScheduledMessageService;
import ak.dev.nibras.app.common.exception.UnauthorizedException;
import ak.dev.nibras.app.common.messages.ChatMessages;
import ak.dev.nibras.app.user.entity.User;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.UUID;

/**
 * BF1 chat endpoints (docs/chat/CHAT_MEDIA_LOCATION.md and CHAT_GROUPS.md, §"BF1 additions"): saved messages,
 * cross-chat drafts and scheduled messages, and group events / meeting points.
 */
@RestController
@RequestMapping("/api/v1")
@RequiredArgsConstructor
public class ChatExtrasController {

    private final SavedMessagesService saved;
    private final ChatDraftService drafts;
    private final ScheduledMessageService scheduled;
    private final GroupEventService events;

    // ── saved messages ──────────────────────────────────────────────────────

    /** The caller's "Saved messages" conversation (created on first call). Use the normal message APIs with its id. */
    @GetMapping("/chat/saved")
    public ConversationResponse savedMessages(@AuthenticationPrincipal User user) {
        return saved.getOrCreate(requireId(user));
    }

    // ── drafts / scheduled across chats ─────────────────────────────────────

    /** Every draft of the caller, newest first (text + selected attachment ids + reply target). */
    @GetMapping("/chat/drafts")
    public List<DraftResponse> myDrafts(@RequestParam(defaultValue = "100") int limit, @AuthenticationPrincipal User user) {
        return drafts.listMine(requireId(user), limit);
    }

    /** Every pending scheduled message of the caller, soonest first. */
    @GetMapping("/chat/scheduled")
    public List<ScheduledMessageResponse> myScheduled(@AuthenticationPrincipal User user) {
        return scheduled.listAllPending(requireId(user));
    }

    // ── group events and meeting points ─────────────────────────────────────

    @PostMapping("/conversations/{id}/events")
    public ResponseEntity<GroupEventService.EventView> createEvent(@PathVariable UUID id,
                                                                   @RequestBody GroupEventService.EventRequest body,
                                                                   @AuthenticationPrincipal User user) {
        return ResponseEntity.status(HttpStatus.CREATED).body(events.create(id, requireId(user), body));
    }

    @GetMapping("/conversations/{id}/events")
    public List<GroupEventService.EventView> listEvents(@PathVariable UUID id,
                                                        @RequestParam(defaultValue = "false") boolean past,
                                                        @RequestParam(defaultValue = "50") int limit,
                                                        @AuthenticationPrincipal User user) {
        return events.list(id, requireId(user), past, limit);
    }

    @GetMapping("/conversations/{id}/events/{eventId}")
    public GroupEventService.EventView getEvent(@PathVariable UUID id, @PathVariable UUID eventId,
                                                @AuthenticationPrincipal User user) {
        return events.get(id, eventId, requireId(user));
    }

    /** Organizer or admin. Send the {@code version} you read: a concurrent change answers 409 EVENT_VERSION_CONFLICT. */
    @PatchMapping("/conversations/{id}/events/{eventId}")
    public GroupEventService.EventView updateEvent(@PathVariable UUID id, @PathVariable UUID eventId,
                                                   @RequestBody GroupEventService.EventRequest body,
                                                   @AuthenticationPrincipal User user) {
        return events.update(id, eventId, requireId(user), body);
    }

    @PostMapping("/conversations/{id}/events/{eventId}/cancel")
    public ResponseEntity<Void> cancelEvent(@PathVariable UUID id, @PathVariable UUID eventId,
                                            @AuthenticationPrincipal User user) {
        events.cancel(id, eventId, requireId(user));
        return ResponseEntity.noContent().build();
    }

    public record RsvpRequest(String response) {}

    /** EVENT: GOING | MAYBE | NOT_GOING; MEETING_POINT: CONFIRMED | NOT_GOING; NONE clears the answer. */
    @PutMapping("/conversations/{id}/events/{eventId}/rsvp")
    public GroupEventService.EventView rsvp(@PathVariable UUID id, @PathVariable UUID eventId, @RequestBody RsvpRequest body,
                                            @AuthenticationPrincipal User user) {
        return events.respond(id, eventId, requireId(user), body == null ? null : body.response());
    }

    private static UUID requireId(User user) {
        if (user == null) throw new UnauthorizedException(ChatMessages.AUTH_REQUIRED_MSG);
        return user.getId();
    }
}
