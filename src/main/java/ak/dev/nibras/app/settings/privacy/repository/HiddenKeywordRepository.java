package ak.dev.nibras.app.settings.privacy.repository;

import ak.dev.nibras.app.common.jdbc.JdbcRepo;
import org.springframework.data.jdbc.repository.query.Query;
import org.springframework.data.jdbc.repository.query.Modifying;
import ak.dev.nibras.app.settings.privacy.entity.HiddenKeyword;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.UUID;

@Repository
public interface HiddenKeywordRepository extends JdbcRepo<HiddenKeyword, UUID> {

    List<HiddenKeyword> findByUserIdOrderByCreatedAtDesc(UUID userId);

    boolean existsByUserIdAndKeywordNormalized(UUID userId, String keywordNormalized);

    @Query("SELECT keyword_normalized FROM hidden_keywords WHERE user_id = :userId")
        List<String> findNormalizedByUser(@Param("userId") UUID userId);

    @Modifying
        @Query("DELETE FROM hidden_keywords WHERE id = :id AND user_id = :userId")
        long deleteByIdAndUserId(@Param("id") UUID id, @Param("userId") UUID userId);
}
