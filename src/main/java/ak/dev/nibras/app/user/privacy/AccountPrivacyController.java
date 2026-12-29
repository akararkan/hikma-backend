package ak.dev.nibras.app.user.privacy;

import ak.dev.nibras.app.common.exception.UnauthorizedException;
import ak.dev.nibras.app.user.entity.User;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.util.*;

/**
 * Account privacy setting, follow requests, follower removal and batch follow states
 * (docs/privacy/PRIVATE_ACCOUNTS.md §3–§5). Everything is the signed-in user's own data.
 */
@RestController
public class AccountPrivacyController {

    public record UpdateRequest(String accountPrivacy, Boolean autoApproveOnPublic) { }

    public record RequestItem(UUID requesterId, String username, String displayName, String avatarUrl,
                              boolean verified, java.time.Instant requestedAt, FollowState followState) { }

    public record SentItem(UUID targetId, String username, String displayName, String avatarUrl,
                           boolean verified, java.time.Instant requestedAt) { }

    private final AccountPrivacyService privacy;

    public AccountPrivacyController(AccountPrivacyService privacy) { this.privacy = privacy; }

    // ── settings ──────────────────────────────────────────────────────────────

    @GetMapping("/api/v1/settings/privacy/account")
    public Map<String, Object> get(@AuthenticationPrincipal User user) {
        return view(privacy.settings(me(user)));
    }

    @PutMapping("/api/v1/settings/privacy/account")
    public Map<String, Object> update(@AuthenticationPrincipal User user, @RequestBody UpdateRequest body) {
        UUID me = me(user);
        return view(privacy.update(me, body == null ? null : body.accountPrivacy(),
                body == null ? null : body.autoApproveOnPublic()));
    }

    private static Map<String, Object> view(AccountPrivacyService.SettingsView v) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("accountPrivacy", v.accountPrivacy().name());
        m.put("autoApproveOnPublic", v.autoApproveOnPublic());
        m.put("pendingRequests", v.pendingRequests());
        if (v.approvedOnSwitch() != null) m.put("approvedOnSwitch", v.approvedOnSwitch());
        return m;
    }

    // ── incoming requests ─────────────────────────────────────────────────────

    @GetMapping("/api/v1/users/me/follow-requests")
    public Map<String, Object> incoming(@AuthenticationPrincipal User user,
                                        @RequestParam(defaultValue = "0") int page,
                                        @RequestParam(defaultValue = "20") int size) {
        UUID me = me(user);
        int s = privacy.clampSize(size);
        List<AccountPrivacyStore.RequestRow> rows = privacy.incoming(me, page, s);
        Map<UUID, FollowState> states = privacy.followStates(me, rows.stream().map(AccountPrivacyStore.RequestRow::userId).toList());
        List<RequestItem> items = rows.stream().map(r -> new RequestItem(r.userId(), r.username(), r.displayName(),
                r.avatarUrl(), r.verified(), r.requestedAt(), states.getOrDefault(r.userId(), FollowState.NONE))).toList();
        return pageOf(items, privacy.incomingCount(me), page, s);
    }

    @GetMapping("/api/v1/users/me/follow-requests/count")
    public Map<String, Object> count(@AuthenticationPrincipal User user) {
        return Map.of("count", privacy.incomingCount(me(user)));
    }

    @GetMapping("/api/v1/users/me/follow-requests/sent")
    public Map<String, Object> sent(@AuthenticationPrincipal User user,
                                    @RequestParam(defaultValue = "0") int page,
                                    @RequestParam(defaultValue = "20") int size) {
        UUID me = me(user);
        int s = privacy.clampSize(size);
        List<SentItem> items = privacy.outgoing(me, page, s).stream().map(r -> new SentItem(r.userId(), r.username(),
                r.displayName(), r.avatarUrl(), r.verified(), r.requestedAt())).toList();
        return pageOf(items, privacy.outgoingCount(me), page, s);
    }

    @PostMapping("/api/v1/users/me/follow-requests/{requesterId}/approve")
    public Map<String, Object> approve(@AuthenticationPrincipal User user, @PathVariable UUID requesterId) {
        UUID me = me(user);
        privacy.approve(me, requesterId);
        return Map.of("requesterId", requesterId, "status", "APPROVED",
                "followState", privacy.followState(me, requesterId).name());
    }

    @PostMapping("/api/v1/users/me/follow-requests/{requesterId}/decline")
    @ResponseStatus(org.springframework.http.HttpStatus.NO_CONTENT)
    public void decline(@AuthenticationPrincipal User user, @PathVariable UUID requesterId) {
        privacy.decline(me(user), requesterId);
    }

    @PostMapping("/api/v1/users/me/follow-requests/approve-all")
    public Map<String, Object> approveAll(@AuthenticationPrincipal User user) {
        return Map.of("approved", privacy.approveAll(me(user)));
    }

    // ── my own outgoing request / followers ──────────────────────────────────

    @DeleteMapping("/api/v1/users/{id}/follow-request")
    @ResponseStatus(org.springframework.http.HttpStatus.NO_CONTENT)
    public void cancel(@AuthenticationPrincipal User user, @PathVariable UUID id) {
        privacy.cancel(me(user), id);                       // idempotent
    }

    @DeleteMapping("/api/v1/users/me/followers/{userId}")
    @ResponseStatus(org.springframework.http.HttpStatus.NO_CONTENT)
    public void removeFollower(@AuthenticationPrincipal User user, @PathVariable UUID userId) {
        privacy.removeFollower(me(user), userId);           // idempotent and silent
    }

    // ── batch follow state ───────────────────────────────────────────────────

    @GetMapping("/api/v1/users/follow-states")
    public Map<String, Object> followStates(@AuthenticationPrincipal User user, @RequestParam List<UUID> ids) {
        List<UUID> list = ids == null ? List.of() : ids.stream().filter(Objects::nonNull).distinct().limit(100).toList();
        UUID viewer = user == null ? null : user.getId();
        Map<String, String> states = new LinkedHashMap<>();
        privacy.followStates(viewer, list).forEach((k, v) -> states.put(k.toString(), v.name()));
        List<String> priv = privacy.privateAmong(list).stream().map(UUID::toString).sorted().toList();
        return Map.of("states", states, "private", priv);
    }

    // ─────────────────────────────────────────────────────────────────────────

    private static Map<String, Object> pageOf(List<?> items, long total, int page, int size) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("content", items);
        m.put("totalElements", total);
        m.put("totalPages", size <= 0 ? 0 : (int) ((total + size - 1) / size));
        m.put("number", Math.max(0, page));
        m.put("size", size);
        return m;
    }

    private static UUID me(User user) {
        if (user == null) throw new UnauthorizedException("Authentication required");
        return user.getId();
    }
}
