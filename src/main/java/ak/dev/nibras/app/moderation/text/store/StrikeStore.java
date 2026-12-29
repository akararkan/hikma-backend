package ak.dev.nibras.app.moderation.text.store;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

/** {@code mod_text_strike}: pending, active, cancelled (kept, never deleted by the app except on account erasure). */
public interface StrikeStore {

    record Row(long id, UUID userId, UUID decisionId, String state, Instant createdAt, Instant activeFrom, Instant expiresAt) {
    }

    void insertPending(UUID userId, UUID decisionId, Instant now);

    void insertActive(UUID userId, UUID decisionId, Instant now, Instant expiresAt);

    /** pending to active (starts now, ends {@code expiresAt}); false when it was not pending. */
    boolean activate(UUID decisionId, Instant now, Instant expiresAt);

    /** pending or active to cancelled; false when there was nothing to cancel. */
    boolean cancel(UUID decisionId);

    Optional<Row> findByDecision(UUID decisionId);

    /** The pending or active strike of any decision about this item, if there is one (one item earns at most one strike). */
    Optional<Row> liveForEntity(String entityType, String entityRef);

    long activeCount(UUID userId, Instant now);

    int deleteForUser(UUID userId);
}
