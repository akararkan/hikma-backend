package ak.dev.nibras.app.moderation.text.service;

import java.util.UUID;

/** Is this person staff (ADMIN)? Staff are always inside the roll-out of an enforced surface. */
@FunctionalInterface
public interface StaffCheck {
    boolean isStaff(UUID userId);
}
