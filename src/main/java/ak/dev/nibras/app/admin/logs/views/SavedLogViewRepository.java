package ak.dev.nibras.app.admin.logs.views;

import org.springframework.data.jdbc.repository.query.Query;
import ak.dev.nibras.app.common.jdbc.JdbcRepo;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface SavedLogViewRepository extends JdbcRepo<SavedLogView, UUID> {

    @Query("SELECT * FROM admin_saved_log_views WHERE admin_id = :adminId ORDER BY created_at")
    List<SavedLogView> forAdmin(@Param("adminId") UUID adminId);

    @Query("SELECT * FROM admin_saved_log_views WHERE id = :id AND admin_id = :adminId")
    Optional<SavedLogView> findOwned(@Param("id") UUID id, @Param("adminId") UUID adminId);
}
