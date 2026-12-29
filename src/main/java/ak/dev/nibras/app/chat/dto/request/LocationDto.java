package ak.dev.nibras.app.chat.dto.request;

import com.fasterxml.jackson.annotation.JsonInclude;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import lombok.Data;

/** Payload of a {@code LOCATION} message (also round-tripped in responses). */
@Data
@JsonInclude(JsonInclude.Include.NON_NULL)
public class LocationDto {

    @DecimalMin(value = "-90.0") @DecimalMax(value = "90.0")
    private Double latitude;

    @DecimalMin(value = "-180.0") @DecimalMax(value = "180.0")
    private Double longitude;

    /** Venue/place name (optional). */
    @Size(max = 120)
    private String name;

    @Size(max = 200)
    private String address;

    /** Live location — the sender keeps updating it client-side. */
    private boolean live;

    /** Live location validity window in seconds (client-interpreted). */
    private Integer livePeriodSeconds;

    // ── CH1 (docs/chat/CHAT_MEDIA_LOCATION.md §6): all optional, additive ──────────────────────────
    /** Horizontal accuracy in metres as the device reported it (≥ 0). */
    private Double accuracyMeters;
    /** The user chose "approximate": the server rounds the coordinates to ~100 m (three decimals). */
    private Boolean approximate;
    /** Request-only: the device flagged this position as mocked/spoofed. Never stored. */
    @com.fasterxml.jackson.annotation.JsonProperty(access = com.fasterxml.jackson.annotation.JsonProperty.Access.WRITE_ONLY)
    private Boolean mocked;
    /** Response-only: set by the server when the position was reported as mocked (policy ALLOW_UNVERIFIED). */
    private Boolean unverified;
    /** Live shares: the {@code chat_live_location_sessions} id. A live message carries NO coordinates. */
    private java.util.UUID sessionId;
    /** Live shares: when the share ends (UTC). */
    private java.time.Instant endsAt;
}
