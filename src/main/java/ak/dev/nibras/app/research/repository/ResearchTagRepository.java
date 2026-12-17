package ak.dev.nibras.app.research.repository;

import ak.dev.nibras.app.common.jdbc.JdbcRepo;
import ak.dev.nibras.app.common.jdbc.Paging;
import ak.dev.nibras.app.common.jdbc.ObjectArrayRowMapper;
import org.springframework.data.jdbc.repository.query.Query;
import org.springframework.data.jdbc.repository.query.Modifying;
import org.springframework.data.repository.query.Param;
import org.springframework.data.domain.Pageable;
import ak.dev.nibras.app.research.entity.ResearchTag;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.UUID;

@Repository
public interface ResearchTagRepository extends JdbcRepo<ResearchTag, UUID> {

    @Modifying
    @Query("DELETE FROM research_tags WHERE research_id = :researchId")
    void deleteAllByResearchId(@Param("researchId") UUID researchId);

    /** Trending tags: most used in published researches */
    default List<Object[]> findTrendingTags(Pageable pageable) {
        return findTrendingTagRows(Paging.limit(pageable), Paging.offset(pageable));
    }

    @Query(value = """
        SELECT t.tag_name, COUNT(*) AS cnt
        FROM research_tags t
        JOIN researches r ON r.id = t.research_id
        WHERE r.status = 'PUBLISHED' AND r.deleted_at IS NULL
        GROUP BY t.tag_name
        ORDER BY cnt DESC
        LIMIT :limit OFFSET :offset
        """, rowMapperClass = ObjectArrayRowMapper.class)
    List<Object[]> findTrendingTagRows(@Param("limit") int limit, @Param("offset") long offset);

    @Query("SELECT * FROM research_tags WHERE research_id = ANY(:researchIds)")
    List<ResearchTag> findByResearchIds(@Param("researchIds") UUID[] researchIds);
}
