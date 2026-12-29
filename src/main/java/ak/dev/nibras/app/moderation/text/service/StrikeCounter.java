package ak.dev.nibras.app.moderation.text.service;

import java.util.UUID;

/** How many active strikes a person carries (the old strikes and the v2 strikes together). */
@FunctionalInterface
public interface StrikeCounter {
    long activeCount(UUID userId);
}
