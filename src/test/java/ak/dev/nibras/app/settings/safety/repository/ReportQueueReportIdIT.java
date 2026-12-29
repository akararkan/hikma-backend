package ak.dev.nibras.app.settings.safety.repository;

import ak.dev.nibras.app.chat.extras.ChatDbSupport;
import ak.dev.nibras.app.common.jdbc.ObjectArrayRowMapper;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.springframework.data.jdbc.repository.query.Query;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;

import java.lang.reflect.Method;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * BF1: the grouped report queue now returns the report ids of each group (so the admin opens the workbench by id).
 * Runs the repository's REAL {@code @Query} text against the local Postgres (read-only, rolled back).
 */
class ReportQueueReportIdIT extends ChatDbSupport {

    @Test
    void theGroupedQueueQueryParsesAndCarriesReportIds() throws Exception {
        Method m = ReportRepository.class.getMethod("findOpenGroupRows", String[].class, String.class, String.class, int.class, int.class);
        String sql = m.getAnnotation(Query.class).value();
        Integer tables = jdbc.getJdbcTemplate().queryForObject(
                "SELECT count(*) FROM information_schema.tables WHERE table_name = 'reports'", Integer.class);
        Assumptions.assumeTrue(tables != null && tables == 1, "no reports table");
        // Two reports in one group (rolled back): the oldest is the group's reportId, the newest its latestReportId.
        java.util.UUID target = java.util.UUID.randomUUID(), first = java.util.UUID.randomUUID(), latest = java.util.UUID.randomUUID();
        String group = "BF1-TEST-" + target;
        jdbc.update("""
                INSERT INTO reports (id, reporter_id, state, target_id, target_type, reason, group_key, created_at, updated_at)
                VALUES (:id, :rep, 'SUBMITTED', :t, 'GROUP', 'SPAM', :g, :at, :at)
                """, new MapSqlParameterSource("id", first).addValue("rep", java.util.UUID.randomUUID()).addValue("t", target)
                .addValue("g", group).addValue("at", java.sql.Timestamp.valueOf("2000-01-01 00:00:00")));
        jdbc.update("""
                INSERT INTO reports (id, reporter_id, state, target_id, target_type, reason, group_key, created_at, updated_at)
                VALUES (:id, :rep, 'SUBMITTED', :t, 'GROUP', 'SPAM', :g, :at, :at)
                """, new MapSqlParameterSource("id", latest).addValue("rep", java.util.UUID.randomUUID()).addValue("t", target)
                .addValue("g", group).addValue("at", java.sql.Timestamp.valueOf("2000-01-02 00:00:00")));
        List<Object[]> rows = jdbc.query(sql, new MapSqlParameterSource("states", new String[]{"SUBMITTED", "TRIAGED", "RESOLVED", "DISMISSED"})
                .addValue("targetType", null).addValue("reason", null).addValue("limit", 5).addValue("offset", 0), new ObjectArrayRowMapper());
        Object[] mine = rows.stream().filter(r -> group.equals(String.valueOf(r[0]))).findFirst().orElseThrow();
        assertEquals(first.toString(), String.valueOf(mine[9]));
        assertEquals(latest.toString(), String.valueOf(mine[10]));
        for (Object[] r : rows) {
            assertEquals(11, r.length, "9 legacy columns + first/latest report id");
            assertNotNull(r[9], "first_report_id");
            assertNotNull(r[10], "latest_report_id");
            assertDoesNotThrow(() -> java.util.UUID.fromString(String.valueOf(r[9])));
        }
    }
}
