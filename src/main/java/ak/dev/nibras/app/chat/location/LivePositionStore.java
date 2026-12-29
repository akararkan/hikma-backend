package ak.dev.nibras.app.chat.location;

import java.time.Duration;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Where the LATEST position of a live share lives (spec §6.4: Redis, with an expiry just after the end, no trail).
 * One slot per session — a new position overwrites the old one. Also tracks which viewers currently have the map
 * open, so a position is pushed only to them.
 */
public interface LivePositionStore {

    /** Server-clock receive time, so a client with a wrong clock cannot fake freshness. */
    record Stored(double lat, double lng, Double accuracyM, long epochMs) {}

    void put(UUID sessionId, Stored position, Duration ttl);

    Optional<Stored> get(UUID sessionId);

    void delete(UUID sessionId);

    /** Marks {@code viewer} as watching for the next {@code ttl}. */
    void watch(UUID sessionId, UUID viewer, Duration ttl);

    Set<UUID> watchers(UUID sessionId);
}
