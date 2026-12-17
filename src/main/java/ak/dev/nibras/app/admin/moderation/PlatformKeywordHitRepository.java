package ak.dev.nibras.app.admin.moderation;

import ak.dev.nibras.app.common.jdbc.JdbcRepo;
import ak.dev.nibras.app.common.jdbc.Paging;
import org.springframework.data.jdbc.repository.query.Query;
import org.springframework.data.repository.query.Param;
import java.util.List;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;

import java.util.UUID;

public interface PlatformKeywordHitRepository extends JdbcRepo<PlatformKeywordHit, UUID> {

    /** Unresolved keyword hits, oldest first (the review queue). */
    default Page<PlatformKeywordHit> openHits(Pageable pageable) {
        return Paging.of(pageable, openHitsRows(Paging.limit(pageable), Paging.offset(pageable)), () -> openHitsCount());
    }

    @Query("""
        SELECT * FROM platform_keyword_hits
        WHERE resolved = FALSE
        ORDER BY created_at ASC
        LIMIT :limit OFFSET :offset
        """)
    List<PlatformKeywordHit> openHitsRows(@Param("limit") int limit, @Param("offset") long offset);

    @Query("SELECT COUNT(*) FROM platform_keyword_hits WHERE resolved = FALSE")
    long openHitsCount();
}
