package ak.dev.nibras.app.guest.web;

import ak.dev.nibras.app.guest.config.GuestProperties;
import ak.dev.nibras.app.guest.rules.GuestRules;
import org.springframework.stereotype.Component;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

/**
 * The kill switch and the staged roll-out of guest mode. {@code nibras.guest.enabled} (GUEST_MODE_ENABLED) off: every public route answers the
 * same 404 as a hidden item. {@code nibras.guest.rollout-percent} below 100: a guest is in when the bucket of its guest id (SHA-256, 0 to 99) is
 * under the percentage; a request with no valid guest id has no bucket, so it is in ONLY at 100.
 */
@Component
public class GuestFeatureGuard {

    private final GuestProperties props;

    public GuestFeatureGuard(GuestProperties props) {
        this.props = props;
    }

    public boolean allowed(String guestId) {
        if (!props.isEnabled()) return false;
        int pct = props.getRolloutPercent();
        if (pct >= 100) return true;
        if (pct <= 0 || !GuestRules.isValidGuestId(guestId)) return false;
        return bucket(guestId) < pct;
    }

    /** True while the roll-out is partial (guest mode on, 0 to 99 percent): the answer then depends on the guest id, so no guest answer may be shared by a CDN. */
    public boolean partialRollout() {
        if (!props.isEnabled()) return false;
        int pct = props.getRolloutPercent();
        return pct > 0 && pct < 100;
    }

    /** 0 to 99, stable for one id. */
    public static int bucket(String guestId) {
        try {
            byte[] h = MessageDigest.getInstance("SHA-256").digest(guestId.getBytes(StandardCharsets.UTF_8));
            return (int) ((ByteBuffer.wrap(h).getInt() & 0xFFFFFFFFL) % 100);
        } catch (Exception e) {
            return 100;                                   // cannot hash: nobody is in the roll-out (fail closed)
        }
    }
}
