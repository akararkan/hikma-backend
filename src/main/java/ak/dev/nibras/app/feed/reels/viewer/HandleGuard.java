package ak.dev.nibras.app.feed.reels.viewer;

import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Impersonation guard for handle changes (Reels viewer spec §3.2): a handle may change once per
 * {@code nibras.reels.names.handle-change-days}; the old handle stays reserved for its previous owner for
 * {@code handle-reserve-days}; and a new handle may not be a look-alike ({@link HandleSkeleton}) of a verified
 * account's handle.
 */
@Slf4j
@Component
public class HandleGuard {

    private final ReelMetaStore store;
    private final ReelViewerProperties props;

    public HandleGuard(ReelMetaStore store, ReelViewerProperties props) {
        this.store = store; this.props = props;
    }

    /** Throws when the change must be refused; call before writing the new handle. */
    public void checkChange(UUID userId, String oldHandle, String newHandle) {
        if (newHandle == null || newHandle.equalsIgnoreCase(oldHandle)) return;
        Instant now = Instant.now();
        Optional<Instant> last = store.lastHandleChange(userId);
        int days = props.getNames().getHandleChangeDays();
        if (days > 0 && last.isPresent() && last.get().plus(Duration.ofDays(days)).isAfter(now)) {
            throw new ReelViewerException(HttpStatus.TOO_MANY_REQUESTS, "HANDLE_CHANGE_TOO_SOON",
                    "You can change your username once every " + days + " days.");
        }
        if (store.reservedForOther(newHandle, userId, now)) {
            throw new ReelViewerException(HttpStatus.CONFLICT, "HANDLE_RESERVED", "That username isn't available.");
        }
        for (Map.Entry<UUID, String> v : store.verifiedHandles()) {
            if (v.getKey().equals(userId)) continue;
            if (HandleSkeleton.confusable(newHandle, v.getValue())) {
                throw new ReelViewerException(HttpStatus.CONFLICT, "HANDLE_LOOKALIKE",
                        "That username looks too much like another account's.");
            }
        }
    }

    /** Record a completed change (rate limit + reservation of the old handle). */
    public void recordChange(UUID userId, String oldHandle, String newHandle) {
        if (oldHandle == null || newHandle == null || oldHandle.equalsIgnoreCase(newHandle)) return;
        Instant now = Instant.now();
        try {
            store.recordHandleChange(userId, oldHandle, newHandle, now, now.plus(Duration.ofDays(props.getNames().getHandleReserveDays())));
        } catch (Exception e) {
            log.warn("[HANDLE] could not record handle change for {}: {}", userId, e.getMessage());
        }
    }

    /** Display name as stored (spec §3.2): sanitized; a fake badge stripped or refused per policy. */
    public String sanitizeDisplayName(String raw) {
        if (raw == null) return null;
        if ("REJECT".equalsIgnoreCase(props.getNames().getFakeBadgePolicy()) && DisplayNames.endsWithFakeBadge(raw)) {
            throw new ReelViewerException(HttpStatus.BAD_REQUEST, "DISPLAY_NAME_FAKE_BADGE",
                    "Display names can't end with a verification-style mark.");
        }
        String s = DisplayNames.sanitize(raw, props.getNames().getDisplayNameMaxGraphemes(), true);
        if (s == null && !raw.isBlank()) {
            throw new ReelViewerException(HttpStatus.BAD_REQUEST, "DISPLAY_NAME_INVISIBLE", "Display names need visible characters.");
        }
        return s == null ? "" : s;
    }
}
