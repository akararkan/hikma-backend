package ak.dev.nibras.app.user.controller;

import ak.dev.nibras.app.common.cache.RateLimiter;
import ak.dev.nibras.app.security.SecurityUtils;
import ak.dev.nibras.app.user.dto.request.*;
import ak.dev.nibras.app.user.dto.response.*;
import ak.dev.nibras.app.user.service.UserService;
import ak.dev.nibras.app.user.service.UserStatsService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.web.PageableDefault;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.time.Duration;
import java.util.UUID;

@RestController
@RequestMapping("/api/v1/users")
@RequiredArgsConstructor
public class UserController {

    private final UserService userService;
    private final UserStatsService userStatsService;
    private final RateLimiter rateLimiter;

    static final int EMAIL_LOOKUPS_PER_MINUTE = 20;

    // ── Profile stats ──────────────────────────────────────────────────────────

    /**
     * Public profile stat counts — posts / research / questions / followers /
     * following — computed live from each source. Anonymous-safe. Works for the
     * caller's own profile or anyone else's; pass the user id.
     */
    @GetMapping("/{id}/stats")
    public ResponseEntity<UserStatsResponse> getStats(@PathVariable UUID id) {
        return ResponseEntity.ok(userStatsService.statsFor(id));
    }

    // ── Identity read ─────────────────────────────────────────────────────────

    @GetMapping("/me")
    @PreAuthorize("isAuthenticated()")
    public ResponseEntity<UserResponse> getMe() {
        return ResponseEntity.ok(userService.getMyProfile());
    }

    @GetMapping("/{id}")
    public ResponseEntity<UserResponse> getById(@PathVariable UUID id) {
        return ResponseEntity.ok(userService.getProfile(id));
    }

    @GetMapping("/username/{username}")
    public ResponseEntity<UserResponse> getByUsername(@PathVariable String username) {
        return ResponseEntity.ok(userService.getProfileByUsername(username));
    }

    /**
     * Exact e-mail lookup (the people search resolves a typed address through it). It answers "is this address on
     * Nibras", so it is never anonymous: signed-in callers only, at most {@value #EMAIL_LOOKUPS_PER_MINUTE} lookups a
     * minute per member, and the answer is the stranger view (the address itself is returned only to its owner or ADMIN).
     */
    @GetMapping("/email/{email}")
    @PreAuthorize("isAuthenticated()")
    public ResponseEntity<UserResponse> getByEmail(@PathVariable String email) {
        UUID me = SecurityUtils.requireCurrentUserId();
        rateLimiter.check("user-email-lookup", me, EMAIL_LOOKUPS_PER_MINUTE, Duration.ofMinutes(1));
        return ResponseEntity.ok(userService.getProfileByEmail(email));
    }

    // ── Auth-layer identity update (fname, lname, username) ───────────────────

    @PatchMapping("/me")
    @PreAuthorize("isAuthenticated()")
    public ResponseEntity<UserResponse> updateIdentity(
            @Valid @RequestBody UpdateProfileRequest request) {
        return ResponseEntity.ok(userService.updateProfile(request));
    }

    // ── Search ────────────────────────────────────────────────────────────────

    @GetMapping("/search")
    public ResponseEntity<Page<UserResponse>> search(
            @RequestParam(defaultValue = "") String q,
            @RequestParam(required = false) Boolean eligibleContributor,
            @PageableDefault(size = 20) Pageable pageable) {
        // eligibleContributor=true → the co-author picker: any member can be added by the owner
        return ResponseEntity.ok(Boolean.TRUE.equals(eligibleContributor)
                ? userService.searchEligibleContributors(q, pageable)
                : userService.searchUsers(q, pageable));
    }

    // ── Links ─────────────────────────────────────────────────────────────────

    @PostMapping("/me/links")
    @PreAuthorize("isAuthenticated()")
    public ResponseEntity<UserLinkResponse> addLink(
            @Valid @RequestBody AddLinkRequest request) {
        return ResponseEntity.status(201).body(userService.addLink(request));
    }

    @PatchMapping("/me/links/{linkId}")
    @PreAuthorize("isAuthenticated()")
    public ResponseEntity<UserLinkResponse> editLink(
            @PathVariable UUID linkId,
            @Valid @RequestBody EditLinkRequest request) {
        return ResponseEntity.ok(userService.editLink(linkId, request));
    }

    @DeleteMapping("/me/links/{linkId}")
    @PreAuthorize("isAuthenticated()")
    public ResponseEntity<Void> removeLink(@PathVariable UUID linkId) {
        userService.removeLink(linkId);
        return ResponseEntity.noContent().build();
    }

    // ── Contacts ──────────────────────────────────────────────────────────────

    @PostMapping("/me/contacts")
    @PreAuthorize("isAuthenticated()")
    public ResponseEntity<UserContactResponse> addContact(
            @Valid @RequestBody AddContactRequest request) {
        return ResponseEntity.status(201).body(userService.addContact(request));
    }

    @PatchMapping("/me/contacts/{contactId}")
    @PreAuthorize("isAuthenticated()")
    public ResponseEntity<UserContactResponse> editContact(
            @PathVariable UUID contactId,
            @Valid @RequestBody EditContactRequest request) {
        return ResponseEntity.ok(userService.editContact(contactId, request));
    }

    @DeleteMapping("/me/contacts/{contactId}")
    @PreAuthorize("isAuthenticated()")
    public ResponseEntity<Void> removeContact(@PathVariable UUID contactId) {
        userService.removeContact(contactId);
        return ResponseEntity.noContent().build();
    }

    // ── Account ───────────────────────────────────────────────────────────────

    @DeleteMapping("/me")
    @PreAuthorize("isAuthenticated()")
    public ResponseEntity<Void> deleteAccount() {
        userService.deleteMyAccount();
        return ResponseEntity.noContent().build();
    }
}
