package ak.dev.nibras.app.admin.logs.views;

import ak.dev.nibras.app.admin.logs.views.SavedLogViewContracts.CreateSavedLogViewCommand;
import ak.dev.nibras.app.admin.logs.views.SavedLogViewContracts.DeleteSavedLogViewCommand;
import ak.dev.nibras.app.admin.logs.views.SavedLogViewContracts.ListSavedLogViewsQuery;
import ak.dev.nibras.app.common.exception.ResourceNotFoundException;
import ak.dev.nibras.app.cqrs.CommandHandler;
import ak.dev.nibras.app.cqrs.QueryHandler;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.UUID;

/** Command / query handlers for per-admin saved Log-Explorer views. */
public final class SavedLogViewHandlers {

    private SavedLogViewHandlers() { }

    private static final String STAFF = "hasAnyRole('ADMIN','MODERATOR','SUPPORT','ANALYST')";

    @Component
    @RequiredArgsConstructor
    public static class ListHandler implements QueryHandler<ListSavedLogViewsQuery, List<SavedLogViewDto>> {

        private final SavedLogViewRepository repository;
        private final SavedLogViewMapper mapper;

        /** First visit seeds the starter views, so it writes: it gets its own read-write transaction
         *  instead of joining the mediator's read-only one. */
        @Override
        @PreAuthorize(STAFF)
        @Transactional(propagation = Propagation.REQUIRES_NEW)
        public List<SavedLogViewDto> handle(ListSavedLogViewsQuery query) {
            List<SavedLogView> views = repository.forAdmin(query.adminId());
            if (views.isEmpty()) {
                views = repository.saveAll(defaults(query.adminId()));
            }
            return mapper.toDtos(views);
        }

        private static List<SavedLogView> defaults(UUID adminId) {
            return List.of(
                    SavedLogView.create(adminId, "Failed logins 24h", "store:login outcome:FAILED since:24h"),
                    SavedLogView.create(adminId, "Admin actions 7d", "store:audit path:/api/v1/admin/* since:7d"),
                    SavedLogView.create(adminId, "Settings churn 24h", "store:settings since:24h"),
                    SavedLogView.create(adminId, "Reports today", "store:reports since:24h"),
                    SavedLogView.create(adminId, "DLQ today", "store:dlq since:24h"));
        }
    }

    @Component
    @RequiredArgsConstructor
    public static class CreateHandler implements CommandHandler<CreateSavedLogViewCommand, SavedLogViewDto> {

        private final SavedLogViewRepository repository;
        private final SavedLogViewMapper mapper;

        @Override
        @PreAuthorize(STAFF)
        public SavedLogViewDto handle(CreateSavedLogViewCommand cmd) {
            return mapper.toDto(repository.save(SavedLogView.create(cmd.adminId(), cmd.name(), cmd.query())));
        }
    }

    @Component
    @RequiredArgsConstructor
    public static class DeleteHandler implements CommandHandler<DeleteSavedLogViewCommand, Void> {

        private final SavedLogViewRepository repository;

        @Override
        @PreAuthorize(STAFF)
        public Void handle(DeleteSavedLogViewCommand cmd) {
            SavedLogView view = repository.findOwned(cmd.id(), cmd.adminId())
                    .orElseThrow(() -> new ResourceNotFoundException("SavedLogView", "id", cmd.id()));
            repository.delete(view);
            return null;
        }
    }
}
