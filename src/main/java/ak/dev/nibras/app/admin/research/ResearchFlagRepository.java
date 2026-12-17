package ak.dev.nibras.app.admin.research;

import ak.dev.nibras.app.common.jdbc.JdbcRepo;
import ak.dev.nibras.app.common.jdbc.Paging;
import org.springframework.data.jdbc.repository.query.Query;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.UUID;

public interface ResearchFlagRepository extends JdbcRepo<ResearchFlag, UUID> {

    /** Full flag history of one research item, newest first. */
    @Query("SELECT * FROM research_flags WHERE research_id = :researchId ORDER BY created_at DESC")
    List<ResearchFlag> flagsFor(@Param("researchId") UUID researchId);

    /** The open-flag review queue, oldest first (FIFO). */
    default Page<ResearchFlag> openFlags(Pageable pageable) {
        return Paging.of(pageable, openFlagsRows(Paging.limit(pageable), Paging.offset(pageable)), () -> openFlagsCount());
    }

    @Query("""
        SELECT * FROM research_flags
        WHERE resolved_at IS NULL
        ORDER BY created_at ASC
        LIMIT :limit OFFSET :offset
        """)
    List<ResearchFlag> openFlagsRows(@Param("limit") int limit, @Param("offset") long offset);

    @Query("SELECT COUNT(*) FROM research_flags WHERE resolved_at IS NULL")
    long openFlagsCount();
}
