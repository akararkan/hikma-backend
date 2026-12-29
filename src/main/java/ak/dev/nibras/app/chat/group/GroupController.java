package ak.dev.nibras.app.chat.group;

import ak.dev.nibras.app.chat.dto.request.UpdateConversationRequest;
import ak.dev.nibras.app.chat.dto.response.ConversationResponse;
import ak.dev.nibras.app.chat.dto.response.MemberResponse;
import ak.dev.nibras.app.chat.dto.response.MessagePage;
import ak.dev.nibras.app.chat.dto.response.MessageResponse;
import ak.dev.nibras.app.chat.dto.GroupSettings;
import ak.dev.nibras.app.chat.service.ConversationService;
import ak.dev.nibras.app.chat.service.MessageQueryService;
import ak.dev.nibras.app.chat.service.MessageService;
import ak.dev.nibras.app.common.exception.BadRequestException;
import ak.dev.nibras.app.common.exception.UnauthorizedException;
import ak.dev.nibras.app.common.messages.ChatMessages;
import ak.dev.nibras.app.user.entity.User;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.Size;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Group chat v2 API (docs/chat/CHAT_GROUPS.md). Additive: every legacy route keeps working. Authorization is enforced
 * in the services, never here — this class only maps HTTP to calls and the caller's id.
 */
@RestController
@RequestMapping("/api/v1")
@RequiredArgsConstructor
@PreAuthorize("isAuthenticated()")
public class GroupController {

    private final GroupGovernanceService governance;
    private final ConversationService conversationService;
    private final MessageQueryService queryService;
    private final MessageService messageService;
    private final MessageInfoService messageInfo;
    private final GroupProperties props;
    private final ak.dev.nibras.app.chat.service.PollService pollService;

    // ── settings & permissions ───────────────────────────────────────────────

    /** Effective settings + what the caller may do (clients grey out controls from {@code myPermissions}). */
    @GetMapping("/conversations/{id}/group/settings")
    public GroupGovernanceService.SettingsView settings(@PathVariable UUID id, @AuthenticationPrincipal User user) {
        return governance.settingsView(id, me(user));
    }

    /** Partial update: v2 knobs left out of the body are left unchanged. Admins/owner only. */
    @PatchMapping("/conversations/{id}/group/settings")
    public ConversationResponse updateSettings(@PathVariable UUID id, @RequestBody GroupSettings body,
                                               @AuthenticationPrincipal User user) {
        UpdateConversationRequest req = new UpdateConversationRequest();
        req.setSettings(body);
        return conversationService.update(id, me(user), req);
    }

    @GetMapping("/conversations/{id}/group/audit")
    public List<GroupGovernanceService.AuditView> audit(@PathVariable UUID id,
                                                        @RequestParam(required = false) Long beforeId,
                                                        @RequestParam(defaultValue = "50") int limit,
                                                        @AuthenticationPrincipal User user) {
        return governance.auditLog(id, me(user), beforeId, limit);
    }

    // ── members ──────────────────────────────────────────────────────────────

    @GetMapping("/conversations/{id}/members/search")
    public List<MemberResponse> searchMembers(@PathVariable UUID id,
                                              @RequestParam(required = false) String q,
                                              @RequestParam(required = false) String lang,
                                              @RequestParam(defaultValue = "30") int limit,
                                              @RequestParam(defaultValue = "0") int offset,
                                              @AuthenticationPrincipal User user) {
        return governance.searchMembers(id, me(user), q, lang, limit, offset);
    }

    @GetMapping("/conversations/{id}/group/bans")
    public List<GroupGovernanceService.BanView> bans(@PathVariable UUID id, @AuthenticationPrincipal User user) {
        return governance.bans(id, me(user));
    }

    @DeleteMapping("/conversations/{id}/group/bans/{userId}")
    public ResponseEntity<Void> unban(@PathVariable UUID id, @PathVariable UUID userId, @AuthenticationPrincipal User user) {
        governance.unban(id, me(user), userId);
        return ResponseEntity.noContent().build();
    }

    // ── join requests (admins) ───────────────────────────────────────────────

    @GetMapping("/conversations/{id}/join-requests")
    public List<GroupGovernanceService.JoinRequestView> joinRequests(@PathVariable UUID id, @AuthenticationPrincipal User user) {
        return governance.joinRequests(id, me(user));
    }

    @PostMapping("/conversations/{id}/join-requests/{userId}/approve")
    public ResponseEntity<Void> approve(@PathVariable UUID id, @PathVariable UUID userId, @AuthenticationPrincipal User user) {
        governance.approveRequest(id, me(user), userId);
        return ResponseEntity.ok().build();
    }

    @PostMapping("/conversations/{id}/join-requests/{userId}/decline")
    public ResponseEntity<Void> decline(@PathVariable UUID id, @PathVariable UUID userId, @AuthenticationPrincipal User user) {
        governance.declineRequest(id, me(user), userId);
        return ResponseEntity.ok().build();
    }

    /** The requester withdraws their own pending request. */
    @DeleteMapping("/conversations/{id}/join-requests/me")
    public ResponseEntity<Void> cancelMine(@PathVariable UUID id, @AuthenticationPrincipal User user) {
        governance.cancelMyRequest(id, me(user));
        return ResponseEntity.noContent().build();
    }

    // ── invitations (the invitee's side) and the invite-link preview ─────────

    @GetMapping("/group-invitations")
    public List<GroupGovernanceService.InvitationView> myInvitations(@AuthenticationPrincipal User user) {
        return governance.myInvitations(me(user));
    }

    @PostMapping("/group-invitations/{conversationId}/accept")
    public ConversationResponse accept(@PathVariable UUID conversationId, @AuthenticationPrincipal User user) {
        return governance.acceptInvitation(conversationId, me(user));
    }

    @PostMapping("/group-invitations/{conversationId}/decline")
    public ResponseEntity<Void> declineInvitation(@PathVariable UUID conversationId, @AuthenticationPrincipal User user) {
        governance.declineInvitation(conversationId, me(user));
        return ResponseEntity.noContent().build();
    }

    /** What an invite link points at: name, photo, description, member count. Needs no membership. */
    @GetMapping("/group-invites/preview")
    public GroupGovernanceService.InvitePreview preview(@RequestParam String token) {
        return governance.preview(token);
    }

    // ── notification preferences & counters ──────────────────────────────────

    public record NotificationPrefs(String mute, boolean mentionsOnly) {}

    /** {@code mute}: 8h | 1w | always | (empty = unmuted). {@code mentionsOnly}: hear only @mentions. */
    @PutMapping("/conversations/{id}/notification-preferences")
    public ResponseEntity<Void> prefs(@PathVariable UUID id, @RequestBody NotificationPrefs body, @AuthenticationPrincipal User user) {
        governance.mute(id, me(user), body.mute() == null || body.mute().isBlank() || body.mute().equalsIgnoreCase("off") ? null : body.mute(),
                body.mentionsOnly());
        return ResponseEntity.noContent().build();
    }

    /** Unread, mention count and the two jump targets ("first unread" is the message after {@code lastReadMessageId}). */
    @GetMapping("/conversations/{id}/counters")
    public GroupGovernanceService.CountersView counters(@PathVariable UUID id, @AuthenticationPrincipal User user) {
        return governance.counters(id, me(user));
    }

    // ── gallery & message info ───────────────────────────────────────────────

    @GetMapping("/conversations/{id}/gallery")
    public MessagePage<MessageResponse> gallery(@PathVariable UUID id,
                                                @RequestParam String tab,
                                                @RequestParam(required = false) Long cursor,
                                                @RequestParam(defaultValue = "30") int limit,
                                                @AuthenticationPrincipal User user) {
        return queryService.galleryByType(id, me(user), tab, cursor, limit);
    }

    @GetMapping("/messages/{messageId}/info")
    public MessageInfoService.Info info(@PathVariable long messageId, @AuthenticationPrincipal User user) {
        return messageInfo.info(messageId, me(user));
    }

    /** Per-option voters of a NON-anonymous poll (403 ANONYMOUS_POLL otherwise). */
    @GetMapping("/messages/{messageId}/poll/voters")
    public Map<Integer, List<ak.dev.nibras.app.chat.service.PollService.VoterView>> pollVoters(
            @PathVariable long messageId, @AuthenticationPrincipal User user) {
        return pollService.voters(messageId, me(user));
    }

    // ── forward to several chats at once ─────────────────────────────────────

    public record ForwardManyRequest(@NotEmpty @Size(max = 20) List<UUID> targetConversationIds, String clientNonce) {}

    public record ForwardOutcome(UUID conversationId, boolean ok, MessageResponse message, String errorCode, String error) {}

    /**
     * Forwards one message to up to {@code nibras.chat.groups.forward-max-targets} chats (default 5) in one action.
     * Each target is independent: a refusal in one (blocked, read-only, announcement mode) never stops the others.
     */
    @PostMapping("/messages/{messageId}/forward-many")
    public ResponseEntity<List<ForwardOutcome>> forwardMany(@PathVariable long messageId,
                                                            @Valid @RequestBody ForwardManyRequest req,
                                                            @AuthenticationPrincipal User user) {
        if (req.targetConversationIds().size() > props.getForwardMaxTargets()) {
            throw new BadRequestException("You can forward to at most " + props.getForwardMaxTargets() + " chats at once.", "FORWARD_LIMIT");
        }
        UUID me = me(user);
        List<ForwardOutcome> out = new ArrayList<>();
        int i = 0;
        for (UUID target : req.targetConversationIds()) {
            String nonce = req.clientNonce() == null ? null : req.clientNonce() + ":" + (i++);
            try {
                out.add(new ForwardOutcome(target, true, messageService.forward(messageId, me, target, nonce), null, null));
            } catch (ak.dev.nibras.app.common.exception.AppException e) {
                out.add(new ForwardOutcome(target, false, null, e.getErrorCode(), e.getMessage()));
            }
        }
        return ResponseEntity.status(HttpStatus.OK).body(out);
    }

    // ── i18n ─────────────────────────────────────────────────────────────────

    /** System-message strings for one language (en / ar / ckb / kmr). Drafts: {@code needsNativeReview} is true for non-English. */
    @GetMapping("/chat/i18n/groups")
    public Map<String, Object> i18n(@RequestParam(defaultValue = "en") String lang) {
        return GroupI18n.catalog(lang);
    }

    private static UUID me(User user) {
        if (user == null) throw new UnauthorizedException(ChatMessages.AUTH_REQUIRED_MSG);
        return user.getId();
    }
}
