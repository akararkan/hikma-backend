package ak.dev.nibras.app.admin.logs.views;

import ak.dev.nibras.app.cqrs.Command;
import ak.dev.nibras.app.cqrs.Query;
import ak.dev.nibras.app.cqrs.flex.CurrentUser;
import ak.dev.nibras.app.cqrs.flex.FlexEndpoint;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.RequestMethod;

import java.util.List;
import java.util.UUID;

/**
 * Endpoint contracts for saved log views. Each record is both the request
 * object (validated before the handler runs) and the declaration of its REST
 * route (FlexAPI) — there is no controller.
 */
public final class SavedLogViewContracts {

    private SavedLogViewContracts() { }

    @FlexEndpoint(method = RequestMethod.GET, path = "/api/v1/admin/logs/views")
    public record ListSavedLogViewsQuery(@CurrentUser UUID adminId)
            implements Query<List<SavedLogViewDto>> { }

    @FlexEndpoint(method = RequestMethod.POST, path = "/api/v1/admin/logs/views", status = HttpStatus.CREATED)
    public record CreateSavedLogViewCommand(@CurrentUser UUID adminId,
                                            @NotBlank @Size(max = 80) String name,
                                            @NotBlank String query)
            implements Command<SavedLogViewDto> { }

    @FlexEndpoint(method = RequestMethod.DELETE, path = "/api/v1/admin/logs/views/{id}", status = HttpStatus.NO_CONTENT)
    public record DeleteSavedLogViewCommand(@CurrentUser UUID adminId, @NotNull UUID id)
            implements Command<Void> { }
}
