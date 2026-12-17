package ak.dev.nibras.app.moderation.repository;

import ak.dev.nibras.app.common.jdbc.JdbcRepo;
import ak.dev.nibras.app.common.jdbc.Paging;
import ak.dev.nibras.app.common.jdbc.ObjectArrayRowMapper;
import org.springframework.data.jdbc.repository.query.Query;
import org.springframework.data.jdbc.repository.query.Modifying;
import ak.dev.nibras.app.moderation.entity.ModerationTrainingExample;
import ak.dev.nibras.app.moderation.enums.TrainingExampleSource;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
public interface ModerationTrainingExampleRepository
        extends JdbcRepo<ModerationTrainingExample, UUID> {

    Optional<ModerationTrainingExample> findByTextHash(String textHash);

    Page<ModerationTrainingExample> findBySourceOrderByAddedAtDesc(TrainingExampleSource source,
                                                                       Pageable pageable);

    Page<ModerationTrainingExample> findAllByOrderByAddedAtDesc(Pageable pageable);

    long countBySource(TrainingExampleSource source);

    long countByAddedAtAfter(LocalDateTime after);

    /** Examples not yet folded into any completed training run — the "worth retraining?" signal. */
    long countByTrainedInVersionIsNull();

    /** The export the training container consumes; capped so one run cannot OOM the container. */
    default List<ModerationTrainingExample> exportAll(Pageable pageable) {
            return exportRows(Paging.limit(pageable), Paging.offset(pageable));
        }

        @Query("SELECT * FROM moderation_training_examples ORDER BY added_at ASC LIMIT :limit OFFSET :offset")
        List<ModerationTrainingExample> exportRows(@Param("limit") int limit, @Param("offset") long offset);

    @Query(value = """
                SELECT SUM(toxic), SUM(severe_toxic), SUM(obscene),
                       SUM(threat), SUM(insult), SUM(identity_hate), COUNT(*)
                FROM moderation_training_examples
                """, rowMapperClass = ObjectArrayRowMapper.class)
        List<Object[]> labelTotals();

    @Modifying
        @Query("UPDATE moderation_training_examples SET trained_in_version = :version WHERE trained_in_version IS NULL")
        int markTrained(@Param("version") String version);
}
