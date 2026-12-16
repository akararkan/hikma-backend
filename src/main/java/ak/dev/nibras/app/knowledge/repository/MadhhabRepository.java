package ak.dev.nibras.app.knowledge.repository;

import ak.dev.nibras.app.knowledge.entity.Madhhab;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

@Repository
public interface MadhhabRepository extends JpaRepository<Madhhab, Integer> {}
