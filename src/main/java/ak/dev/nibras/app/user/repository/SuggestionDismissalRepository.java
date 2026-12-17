package ak.dev.nibras.app.user.repository;

import ak.dev.nibras.app.common.jdbc.JdbcRepo;
import org.springframework.data.jdbc.repository.query.Query;
import ak.dev.nibras.app.user.entity.SuggestionDismissal;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.UUID;

@Repository
public interface SuggestionDismissalRepository
        extends JdbcRepo<SuggestionDismissal, SuggestionDismissal.Key> {

    @Query("SELECT candidate_id FROM suggestion_dismissals WHERE user_id = :userId")
    List<UUID> findDismissedCandidateIds(@Param("userId") UUID userId);
}
