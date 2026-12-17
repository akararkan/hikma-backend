package ak.dev.nibras.app.moderation.repository;

import ak.dev.nibras.app.common.jdbc.JdbcRepo;
import ak.dev.nibras.app.common.jdbc.Sql;
import org.springframework.data.jdbc.repository.query.Query;
import ak.dev.nibras.app.moderation.entity.ModerationCaseField;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.UUID;

@Repository
public interface ModerationCaseFieldRepository extends JdbcRepo<ModerationCaseField, UUID> {

    @Query("SELECT * FROM moderation_case_fields WHERE case_id = :caseId ORDER BY field_name")
        List<ModerationCaseField> findByCaseId(@Param("caseId") UUID caseId);

    /**
     * The fields of a case in the order they were stored (submission order — the
     * review screen shows a poll's question before its options, not alphabetically).
     */
    @Query("SELECT * FROM moderation_case_fields WHERE case_id = :caseId")
    List<ModerationCaseField> findStoredOrderByCaseId(@Param("caseId") UUID caseId);

    default List<ModerationCaseField> findByCaseIds(List<UUID> caseIds) {
            return findByCaseIdArr(Sql.uuids(caseIds));
        }

        @Query("SELECT * FROM moderation_case_fields WHERE case_id = ANY(:caseIds)")
        List<ModerationCaseField> findByCaseIdArr(@Param("caseIds") UUID[] caseIds);
}
