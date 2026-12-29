package ak.dev.nibras.app.settings.discovery.controller;

import ak.dev.nibras.app.guest.settings.GuestSettingsService;
import ak.dev.nibras.app.guest.settings.GuestSettingsService.Snapshot;
import ak.dev.nibras.app.security.SecurityUtils;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

/**
 * Search & discovery flags surface (spec §6): allow-search-by-username / phone /
 * email / QR, and search-engine indexing. The QR token endpoints live in the
 * sibling {@code settings.discovery.qr} controller.
 *
 * <p>Guest mode adds two switches (docs/guest/BRIEF.md 5.2): {@code guestVisible} and {@code searchIndexable}
 * ({@code searchIndexable} is the same choice as {@code indexable} and is reported as false while
 * {@code guestVisible} is false). PUT is a partial update: an absent field stays as it is.
 */
@RestController
@RequestMapping("/api/v1/settings/discovery")
@RequiredArgsConstructor
@PreAuthorize("isAuthenticated()")
public class DiscoverySettingsController {

    private final GuestSettingsService service;

    public record DiscoverabilityResponse(boolean byUsername, boolean byPhone, boolean byEmail,
                                          boolean byQr, boolean indexable,
                                          boolean guestVisible, boolean searchIndexable) {
        static DiscoverabilityResponse of(Snapshot s) {
            var d = s.flags();
            return new DiscoverabilityResponse(d.isByUsername(), d.isByPhone(), d.isByEmail(),
                    d.isByQr(), d.isIndexable(), s.guest().guestVisible(), s.guest().searchIndexable());
        }
    }

    public record UpdateDiscoverabilityRequest(Boolean byUsername, Boolean byPhone, Boolean byEmail,
                                               Boolean byQr, Boolean indexable,
                                               Boolean guestVisible, Boolean searchIndexable) {}

    @GetMapping
    public ResponseEntity<DiscoverabilityResponse> get() {
        return ResponseEntity.ok(DiscoverabilityResponse.of(
                service.get(SecurityUtils.requireCurrentUserId())));
    }

    @PutMapping
    public ResponseEntity<DiscoverabilityResponse> update(@RequestBody UpdateDiscoverabilityRequest req) {
        return ResponseEntity.ok(DiscoverabilityResponse.of(service.update(
                SecurityUtils.requireCurrentUserId(),
                req.byUsername(), req.byPhone(), req.byEmail(), req.byQr(), req.indexable(),
                req.searchIndexable(), req.guestVisible())));
    }
}
