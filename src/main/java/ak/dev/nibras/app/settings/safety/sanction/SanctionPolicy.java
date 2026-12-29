package ak.dev.nibras.app.settings.safety.sanction;

import java.time.LocalDateTime;
import java.util.Collection;

/**
 * Turns a member's sanctions into the two restrictions the rest of the
 * application checks: until when the account is suspended, and until when it
 * may not publish. The longest sanction of each kind wins; a ban suspends
 * until {@link #PERMANENT}.
 */
public final class SanctionPolicy {

    /** "Never ends", in a form every database and JSON client can hold. */
    public static final LocalDateTime PERMANENT = LocalDateTime.of(9999, 12, 31, 23, 59, 59);

    private SanctionPolicy() { }

    public record Restrictions(LocalDateTime suspendedUntil, LocalDateTime postingRestrictedUntil) {
        public static final Restrictions NONE = new Restrictions(null, null);
    }

    public static Restrictions restrictionsOf(Collection<UserSanction> sanctions, LocalDateTime now) {
        LocalDateTime suspended = null;
        LocalDateTime posting = null;
        for (UserSanction s : sanctions) {
            if (!s.inForce(now)) continue;
            LocalDateTime until = s.getEndsAt() == null ? PERMANENT : s.getEndsAt();
            switch (s.getType()) {
                case SUSPENSION, BAN -> suspended = later(suspended, until);
                case POSTING_RESTRICTION -> posting = later(posting, until);
                default -> { }
            }
        }
        return new Restrictions(suspended, posting);
    }

    /** "until 26 Dec 2026, 10:00 (UTC)" or "permanently". */
    public static String describeUntil(LocalDateTime until) {
        if (until == null || !until.isBefore(PERMANENT)) return "permanently";
        return "until " + until.format(java.time.format.DateTimeFormatter.ofPattern("d MMM yyyy, HH:mm",
                java.util.Locale.ENGLISH)) + " (UTC)";
    }

    private static LocalDateTime later(LocalDateTime a, LocalDateTime b) {
        return a == null || b.isAfter(a) ? b : a;
    }
}
