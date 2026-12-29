package ak.dev.nibras.app.chat.controller;

import ak.dev.nibras.app.chat.dto.request.TypingRequest;
import ak.dev.nibras.app.chat.dto.response.PresenceResponse;
import ak.dev.nibras.app.chat.realtime.ChatSseService;
import ak.dev.nibras.app.chat.service.PresenceService;
import ak.dev.nibras.app.chat.service.TypingService;
import ak.dev.nibras.app.chat.service.UnreadBadgeCache;
import ak.dev.nibras.app.common.exception.UnauthorizedException;
import ak.dev.nibras.app.common.messages.ChatMessages;
import ak.dev.nibras.app.security.SecurityUtils;
import ak.dev.nibras.app.security.jwt.JwtTokenProvider;
import ak.dev.nibras.app.user.entity.User;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.util.StringUtils;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * The single per-user chat SSE stream plus the ephemeral signals that ride
 * alongside it: typing, presence, and the unread badge. One stream carries every
 * chat event for the user (new messages, edits, deletes, reactions, receipts,
 * typing, presence, group events), multiplexed by {@code event:} name.
 */
@Slf4j
@RestController
@RequestMapping("/api/v1")
@RequiredArgsConstructor
@PreAuthorize("isAuthenticated()")
public class MessagingStreamController {

    private final ChatSseService sseService;
    private final TypingService typingService;
    private final PresenceService presenceService;
    private final UnreadBadgeCache unreadBadge;
    private final JwtTokenProvider jwtTokenProvider;
    private final ak.dev.nibras.app.chat.service.ChatSettingsService chatSettings;
    private final ak.dev.nibras.app.chat.service.StarService starService;
    private final ak.dev.nibras.app.realtime.ticket.RealtimeTicketService tickets;
    private final ak.dev.nibras.app.security.session.SessionDenylist sessionDenylist;
    private final org.springframework.security.core.userdetails.UserDetailsService userDetailsService;

    /** The one SSE stream for all of the caller's conversations. */
    @GetMapping(value = "/messaging/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    @PreAuthorize("permitAll()")
    public SseEmitter stream(@RequestParam(value = "token", required = false) String token,
                             @RequestParam(value = "ticket", required = false) String ticket,
                             HttpServletResponse response) {
        UUID userId = SecurityUtils.getCurrentUserId().orElse(null);
        // Preferred for clients that cannot set a header: a one-time ticket from POST /api/v1/realtime/ticket.
        if (userId == null && StringUtils.hasText(ticket)) {
            userId = tickets.redeem(ticket);
        }
        if (userId == null && StringUtils.hasText(token)) {
            try {
                // The legacy query-token path gets the same checks as the header and STOMP paths: a revoked
                // session or a disabled account no longer opens a stream with a still-unexpired token.
                if (jwtTokenProvider.validateToken(token)
                        && "ACCESS".equals(jwtTokenProvider.getTokenType(token))) {
                    UUID sid = jwtTokenProvider.getSidFromToken(token);
                    boolean revoked = sid != null && sessionDenylist.isDenied(sid);
                    boolean enabled = !revoked
                            && userDetailsService.loadUserByUsername(jwtTokenProvider.getEmailFromToken(token)).isEnabled();
                    if (!revoked && enabled) userId = jwtTokenProvider.getUserIdFromToken(token);
                }
            } catch (Exception ex) {
                log.warn("[CHAT-SSE] query token refused ({})", ex.getClass().getSimpleName());
            }
        }
        if (userId == null) {
            try {
                response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
                response.setContentType(MediaType.TEXT_PLAIN_VALUE);
                response.getWriter().write(ChatMessages.SSE_TOKEN_REQUIRED_MSG);
                response.flushBuffer();
            } catch (Exception ignored) { /* connection closing anyway */ }
            return null;
        }
        response.setHeader("X-Accel-Buffering", "no");
        response.setHeader("Cache-Control", "no-cache, no-store, must-revalidate");
        response.setHeader("Pragma", "no-cache");
        response.setHeader("Connection", "keep-alive");
        return sseService.subscribe(userId);
    }

    /** Ephemeral typing/action indicator to the other members of a conversation
     *  ("typing…", "recording a voice message…", "sending a photo…"). */
    @PostMapping("/conversations/{id}/typing")
    public ResponseEntity<Void> typing(@PathVariable UUID id,
                                       @RequestBody TypingRequest req,
                                       @AuthenticationPrincipal User user) {
        typingService.handleTyping(id, requireId(user), req.isTyping(),
                ak.dev.nibras.app.chat.enums.ChatAction.parse(req.getActivity()));
        return ResponseEntity.ok().build();
    }

    /** Batch presence lookup for a set of users (e.g. a conversation's members). */
    @GetMapping("/presence")
    public ResponseEntity<List<PresenceResponse>> presence(@RequestParam List<UUID> userIds,
                                                           @AuthenticationPrincipal User user) {
        UUID me = requireId(user);
        return ResponseEntity.ok(presenceService.presenceOf(userIds, me));
    }

    /** Total unread badge across all my conversations. */
    @GetMapping("/messaging/unread-count")
    public ResponseEntity<Map<String, Long>> unreadCount(@AuthenticationPrincipal User user) {
        return ResponseEntity.ok(Map.of("count", unreadBadge.total(requireId(user))));
    }

    // ── Chat privacy settings ─────────────────────────────────────────────────────

    @GetMapping("/messaging/settings")
    public ResponseEntity<ak.dev.nibras.app.chat.dto.response.ChatSettingsResponse> getSettings(
            @AuthenticationPrincipal User user) {
        return ResponseEntity.ok(chatSettings.get(requireId(user)));
    }

    @PutMapping("/messaging/settings")
    public ResponseEntity<ak.dev.nibras.app.chat.dto.response.ChatSettingsResponse> updateSettings(
            @RequestBody ak.dev.nibras.app.chat.dto.request.UpdateChatSettingsRequest req,
            @AuthenticationPrincipal User user) {
        return ResponseEntity.ok(chatSettings.update(requireId(user), req));
    }

    // ── Starred messages ──────────────────────────────────────────────────────────

    @GetMapping("/messaging/starred")
    public ResponseEntity<List<ak.dev.nibras.app.chat.dto.response.MessageResponse>> starred(
            @AuthenticationPrincipal User user,
            @org.springframework.data.web.PageableDefault(size = 30) org.springframework.data.domain.Pageable pageable) {
        return ResponseEntity.ok(starService.listStarred(requireId(user), pageable));
    }

    private static UUID requireId(User user) {
        if (user == null) throw new UnauthorizedException(ChatMessages.AUTH_REQUIRED_MSG);
        return user.getId();
    }
}
