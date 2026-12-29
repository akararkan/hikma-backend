package ak.dev.nibras.app.settings.safety.sanction;

import ak.dev.nibras.app.common.pagination.CursorSlice;
import ak.dev.nibras.app.cqrs.Command;
import ak.dev.nibras.app.cqrs.Query;
import ak.dev.nibras.app.cqrs.flex.CurrentUser;
import ak.dev.nibras.app.cqrs.flex.FlexEndpoint;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.RequestMethod;

import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

/** Sanctions API: staff issue and lift, members read their own. Handlers in {@link SanctionHandlers}. */
public final class SanctionContracts {

    private SanctionContracts() { }

    /** One sanction as shown to staff and to the member it concerns. */
    public record SanctionDto(UUID id, UUID userId, SanctionType type, String reason, UUID reportId,
                              UUID issuedBy, LocalDateTime startsAt, LocalDateTime endsAt,
                              LocalDateTime liftedAt, UUID liftedBy, String liftReason,
                              boolean inForce, LocalDateTime createdAt) {

        static SanctionDto of(UserSanction s, LocalDateTime now) {
            return new SanctionDto(s.getId(), s.getUserId(), s.getType(), s.getReason(), s.getReportId(),
                    s.getIssuedBy(), s.getStartsAt(), s.getEndsAt(), s.getLiftedAt(), s.getLiftedBy(),
                    s.getLiftReason(), s.inForce(now), s.getCreatedAt());
        }
    }

    /** A member's standing: what is restricted now, and the history. */
    public record SanctionStatusDto(UUID userId, boolean suspended, LocalDateTime suspendedUntil,
                                    boolean postingRestricted, LocalDateTime postingRestrictedUntil,
                                    List<SanctionDto> sanctions) { }

    /**
     * Warning, posting restriction, suspension or ban. {@code durationHours} is
     * required for a posting restriction or a suspension (1 hour to 1 year) and
     * must be absent otherwise.
     */
    @FlexEndpoint(method = RequestMethod.POST, path = "/api/v1/admin/users/{userId}/sanctions",
            status = HttpStatus.CREATED, stepUp = true)
    public record IssueSanctionCommand(@CurrentUser UUID staffId, @NotNull UUID userId, @NotNull SanctionType type,
                                       @NotBlank @Size(max = 500) String reason,
                                       @Min(1) @Max(8760) Integer durationHours, UUID reportId)
            implements Command<SanctionDto> { }

    @FlexEndpoint(method = RequestMethod.POST, path = "/api/v1/admin/sanctions/{id}/lift", stepUp = true)
    public record LiftSanctionCommand(@CurrentUser UUID staffId, @NotNull UUID id,
                                      @NotBlank @Size(max = 500) String reason)
            implements Command<SanctionDto> { }

    @FlexEndpoint(method = RequestMethod.GET, path = "/api/v1/admin/users/{userId}/sanctions")
    public record UserSanctionsQuery(@CurrentUser UUID staffId, @NotNull UUID userId)
            implements Query<SanctionStatusDto> { }

    /** Every sanction in force, newest first. */
    @FlexEndpoint(method = RequestMethod.GET, path = "/api/v1/admin/sanctions")
    public record SanctionsInForceQuery(@CurrentUser UUID staffId, String cursor, Integer limit)
            implements Query<CursorSlice<SanctionDto>> { }

    /** The signed-in member's own standing and history. */
    @FlexEndpoint(method = RequestMethod.GET, path = "/api/v1/safety/sanctions")
    public record MySanctionsQuery(@CurrentUser UUID userId) implements Query<SanctionStatusDto> { }
}
