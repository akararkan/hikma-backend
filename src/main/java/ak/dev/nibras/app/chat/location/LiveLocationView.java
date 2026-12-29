package ak.dev.nibras.app.chat.location;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.time.Instant;
import java.util.UUID;

/**
 * A live-location share as a client sees it. While {@code state == ACTIVE} it may carry the latest
 * {@link Position}; after the share ends it carries none — there is no trail and no final point unless the owner
 * enabled {@code keep-final-point} (spec §6.4).
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record LiveLocationView(
        UUID sessionId, long messageId, UUID conversationId, UUID userId,
        /** ACTIVE | EXPIRED | STOPPED_BY_USER | REVOKED | PERMISSION_LOST | SIGNED_OUT */
        String state,
        Instant startedAt, Instant endsAt, boolean approximate,
        Position position) {

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Position(double latitude, double longitude, Double accuracyMeters, Instant updatedAt,
                           /** FRESH | STALE ("Updated 3 min ago", grey) | UNAVAILABLE ("Location unavailable") */
                           String freshness) {}
}
