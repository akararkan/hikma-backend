package ak.dev.nibras.app.moderation.safety;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.DefaultTransactionDefinition;

import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Runs the store's SQL against the LOCAL development database inside a transaction that is always rolled back, so
 * nothing persists. Skipped when the database or migration 012 is not there (e.g. CI without Postgres).
 */
class MediaModerationStoreIT {

    DataSourceTransactionManager tm;
    TransactionStatus tx;
    MediaModerationStore store;
    NamedParameterJdbcTemplate jdbc;
    final UUID id = UUID.randomUUID();

    @BeforeEach
    void open() {
        try {
            DriverManagerDataSource ds = new DriverManagerDataSource(
                    System.getenv().getOrDefault("TEST_DB_URL", "jdbc:postgresql://localhost:5432/irc"),
                    System.getenv().getOrDefault("DB_USERNAME", "khi"), System.getenv().getOrDefault("DB_PASSWORD", ""));
            ds.getConnection().close();
            tm = new DataSourceTransactionManager(ds);
            jdbc = new NamedParameterJdbcTemplate(ds);
            Integer n = jdbc.getJdbcTemplate().queryForObject("SELECT count(*) FROM information_schema.tables WHERE table_name IN ('media_moderation','moderation_model_results')", Integer.class);
            Assumptions.assumeTrue(n != null && n == 2, "migration 012 not applied in this database");
            tx = tm.getTransaction(new DefaultTransactionDefinition());
            store = new MediaModerationStore(jdbc, new ObjectMapper());
        } catch (java.sql.SQLException | org.springframework.jdbc.CannotGetJdbcConnectionException e) {
            Assumptions.abort("no local database: " + e.getMessage());
        }
    }

    @AfterEach
    void rollback() { if (tx != null) tm.rollback(tx); }

    private boolean insert(boolean enforcing, boolean hold) {
        return store.insertIfAbsent(id, UUID.randomUUID(), "avatar", "IMAGE", SafetyMode.FULL, enforcing, hold, false, 0.12,
                new ExecutionPlan(true, true, enforcing, hold, "REQUIRED_SURFACE"));
    }

    @Test
    void enrolmentIsIdempotentAndReadableThroughTheProxyLookup() {
        assertTrue(insert(true, true));
        assertFalse(insert(true, true), "re-enrolment keeps the existing row");
        var row = store.find(id).orElseThrow();
        assertEquals("PENDING", row.state());
        assertTrue(row.enforcing() && row.holdRequired());
        assertEquals(0.12, row.firstModelScore(), 1e-6);
        assertTrue(row.executionPlan().contains("REQUIRED_SURFACE"));
        var info = store.blockInfo(id).orElseThrow();
        assertTrue(MediaHoldService.blocks(info), "a PENDING required-surface asset is hidden");
    }

    @Test
    void markScannedStoresTheFusionDecisionAndLiftsTheHoldRequirement() {
        insert(true, true);
        FusionDecision d = FusionPolicyEvaluator.evaluate(FusionInput.image("avatar", 0.9, scores(0.97), true), FusionConfig.defaults());
        UUID caseId = UUID.randomUUID();
        store.markScanned(id, "REJECTED", d, Map.of("kind", "image", "complete", true), caseId, "system", true);
        var row = store.find(id).orElseThrow();
        assertEquals("REJECTED", row.state());
        assertEquals(1, row.fusionVersion());
        assertEquals(Boolean.TRUE, row.modelsAgree());
        assertEquals(List.of("SEXUAL"), row.categories());
        assertEquals(caseId, row.caseId());
        assertTrue(row.fusionResult().contains("S7_VERYHIGH_VERYHIGH_REJECT"));
        assertNotNull(row.scannedAt());
        assertEquals("system", row.decidedBy());
        assertTrue(MediaHoldService.blocks(store.blockInfo(id).orElseThrow()), "REJECTED stays hidden");
        assertTrue(store.setState(id, "APPROVED", "moderator-1"), "a human releases it");
        assertFalse(MediaHoldService.blocks(store.blockInfo(id).orElseThrow()));
        assertFalse(store.setState(id, "APPROVED", "moderator-1"), "no-op when unchanged");
    }

    @Test
    void shadowRowsNeverBlock() {
        insert(false, false);
        store.setState(id, "HELD", "system");
        assertFalse(MediaHoldService.blocks(store.blockInfo(id).orElseThrow()));
    }

    @Test
    void scoresRoundTripPerModelCategoryAndFrameAndFeedTheCache() {
        insert(true, false);
        store.replaceResults(id, ShieldGemmaClient.NAME, List.of(
                new MediaModerationStore.ResultRow(ShieldGemmaClient.NAME, "rev1", "ph1", Category.SEXUAL, 0.1, null, "abc", "p", 12),
                new MediaModerationStore.ResultRow(ShieldGemmaClient.NAME, "rev1", "ph1", Category.DANGEROUS, 0.2, null, "abc", "p", 12),
                new MediaModerationStore.ResultRow(ShieldGemmaClient.NAME, "rev1", "ph1", Category.VIOLENCE, 0.3, null, "abc", "p", 12)));
        assertEquals(3, store.results(id).size());
        var hit = store.cachedScores("abc", ShieldGemmaClient.NAME, "rev1", "ph1", 24).orElseThrow();
        assertEquals(0.3, hit.get(Category.VIOLENCE), 1e-6);
        assertTrue(store.cachedScores("abc", ShieldGemmaClient.NAME, "rev2", "ph1", 24).isEmpty(), "a new model revision invalidates the cache");
        assertTrue(store.cachedScores("abc", ShieldGemmaClient.NAME, "rev1", "ph2", 24).isEmpty(), "a new policy text invalidates the cache");
        // replacing is idempotent per model
        store.replaceResults(id, ShieldGemmaClient.NAME, List.of(
                new MediaModerationStore.ResultRow(ShieldGemmaClient.NAME, "rev1", "ph1", Category.SEXUAL, 0.5, 4000L, null, "frame", 9)));
        assertEquals(1, store.results(id).size());
        assertEquals(4000L, store.results(id).get(0).frameTMs());
    }

    @Test
    void labelsUseOptimisticLocking() {
        insert(true, false);
        assertTrue(store.updateLabels(id, 1, List.of("SEXUAL:CONFIRMED", "VIOLENCE:FALSE_POSITIVE")));
        assertFalse(store.updateLabels(id, 1, List.of("SEXUAL:FALSE_POSITIVE")), "stale revision must lose");
        var row = store.find(id).orElseThrow();
        assertEquals(2, row.revision());
        assertEquals(List.of("SEXUAL:CONFIRMED", "VIOLENCE:FALSE_POSITIVE"), row.reviewLabels());
    }

    @Test
    void listFiltersAndStatsRunAgainstTheRealSchema() {
        insert(true, false);
        store.markScanned(id, "HELD", FusionPolicyEvaluator.evaluate(FusionInput.image("avatar", 0.1, scores(0.9), true), FusionConfig.defaults()),
                Map.of(), null, "system", true);
        assertTrue(store.list("HELD", "avatar", "SEXUAL", false, null, 50, 0).stream().anyMatch(r -> r.assetId().equals(id)));
        assertTrue(store.list("APPROVED", null, null, null, null, 50, 0).stream().noneMatch(r -> r.assetId().equals(id)));
        Map<String, Object> st = store.stats(7);
        assertNotNull(st.get("byState"));
        assertTrue(((Number) st.get("compared")).longValue() >= 1);
        assertNotNull(st.get("latencyMs"));
        assertNotNull(st.get("reviewLabels"));
        assertTrue(store.stuckPending(0, 10).stream().noneMatch(r -> r.assetId().equals(id)), "a scanned row is not stuck");
        assertDoesNotThrow(() -> store.deleteOlderThan(100_000));
    }

    @Test
    void pgArrayQuotesAwkwardValues() {
        assertEquals("{\"A:B\",\"C\\\"D\"}", MediaModerationStore.pgArray(List.of("A:B", "C\"D")));
        assertEquals("{}", MediaModerationStore.pgArray(List.of()));
    }

    private static Map<Category, Double> scores(double sexual) {
        Map<Category, Double> m = new EnumMap<>(Category.class);
        m.put(Category.SEXUAL, sexual); m.put(Category.DANGEROUS, 0.01); m.put(Category.VIOLENCE, 0.01);
        return m;
    }
}
