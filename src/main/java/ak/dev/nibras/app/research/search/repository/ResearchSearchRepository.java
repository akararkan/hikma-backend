package ak.dev.nibras.app.research.search.repository;

import ak.dev.nibras.app.research.search.document.ResearchSearchDocument;
import org.springframework.data.elasticsearch.repository.ElasticsearchRepository;
import org.springframework.stereotype.Repository;

@Repository
public interface ResearchSearchRepository
        extends ElasticsearchRepository<ResearchSearchDocument, String> {}
