package ak.dev.nibras.app.admin.activity;

import ak.dev.nibras.app.common.jdbc.JdbcRepo;
import ak.dev.nibras.app.common.jdbc.Paging;
import org.springframework.data.jdbc.repository.query.Query;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.UUID;

public interface BreakGlassCaseRepository extends JdbcRepo<BreakGlassCase, UUID> {

    /** Cases against one user in a given state (the open-case dedup guard). */
    @Query("SELECT * FROM admin_breakglass_cases WHERE target_user_id = :targetUserId AND status = :status")
    List<BreakGlassCase> casesForTarget(@Param("targetUserId") UUID targetUserId,
                                        @Param("status") BreakGlassCase.Status status);

    /** All cases, newest first. */
    default Page<BreakGlassCase> browse(Pageable pageable) {
        return Paging.of(pageable, browseRows(Paging.limit(pageable), Paging.offset(pageable)), this::count);
    }

    @Query("""
        SELECT * FROM admin_breakglass_cases
        ORDER BY opened_at DESC
        LIMIT :limit OFFSET :offset
        """)
    List<BreakGlassCase> browseRows(@Param("limit") int limit, @Param("offset") long offset);
}
