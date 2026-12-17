package ak.dev.nibras.app.knowledge.repository;

import ak.dev.nibras.app.common.jdbc.JdbcRepo;
import ak.dev.nibras.app.knowledge.entity.Madhhab;
import org.springframework.stereotype.Repository;

@Repository
public interface MadhhabRepository extends JdbcRepo<Madhhab, Integer> {}
