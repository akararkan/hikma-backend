package ak.dev.nibras.app.admin.logs.views;

import ak.dev.nibras.app.cqrs.DtoMapper;
import org.springframework.stereotype.Component;

@Component
class SavedLogViewMapper implements DtoMapper<SavedLogView, SavedLogViewDto> {

    @Override
    public SavedLogViewDto toDto(SavedLogView v) {
        return new SavedLogViewDto(v.getId(), v.getAdminId(), v.getName(), v.getQuery(), v.getCreatedAt());
    }
}
