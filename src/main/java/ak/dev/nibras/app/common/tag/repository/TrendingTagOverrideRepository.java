package ak.dev.nibras.app.common.tag.repository;

import ak.dev.nibras.app.common.jdbc.JdbcRepo;
import ak.dev.nibras.app.common.tag.entity.TrendingTagOverride;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.UUID;

@Repository
public interface TrendingTagOverrideRepository extends JdbcRepo<TrendingTagOverride, UUID> {

    List<TrendingTagOverride> findByRevokedAtIsNull();

    List<TrendingTagOverride> findByTagNormalizedAndRevokedAtIsNull(String tagNormalized);
}
