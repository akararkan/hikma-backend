package ak.dev.nibras.app.admin.moderation;

import ak.dev.nibras.app.common.jdbc.JdbcRepo;
import org.springframework.data.jdbc.repository.query.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface PlatformKeywordRepository extends JdbcRepo<PlatformKeyword, UUID> {

    /** Exact lookup by the normalized (lowercased, trimmed) form. */
    @Query("SELECT * FROM platform_keywords WHERE keyword_normalized = :normalized")
    Optional<PlatformKeyword> byNormalized(@Param("normalized") String normalized);

    @Query("SELECT * FROM platform_keywords WHERE severity = :severity")
    List<PlatformKeyword> bySeverity(@Param("severity") PlatformKeyword.Severity severity);
}
