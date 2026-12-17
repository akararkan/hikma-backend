package ak.dev.nibras.app.admin.logs.views;

import java.time.LocalDateTime;
import java.util.UUID;

/** API contract of a saved log view. */
public record SavedLogViewDto(UUID id, UUID adminId, String name, String query, LocalDateTime createdAt) {
}
