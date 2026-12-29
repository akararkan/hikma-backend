package ak.dev.nibras.app.media.image;

import ak.dev.nibras.app.media.image.ImageModel.Lane;
import ak.dev.nibras.app.media.image.ImageModel.Status;
import ak.dev.nibras.app.media.repository.MediaRenditionRepository;
import ak.dev.nibras.app.research.service.S3StorageService;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.DefaultTransactionDefinition;

import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static ak.dev.nibras.app.media.image.ImageTestSupport.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/**
 * The image store's SQL and the result flow against the LOCAL development database, inside ONE transaction that is
 * always rolled back — nothing persists. Skipped when the database or migration 010 is absent (CI without Postgres).
 * Proves what mocks cannot: the compare-and-set, the exactly-once job claim, the natural-key upsert and alias wiring.
 */
class ImageStoreResultIT {

    DataSourceTransactionManager tm;
    TransactionStatus tx;
    NamedParameterJdbcTemplate jdbc;
    ImageStore store;
    ImageResultService results;
    ImageOptimizationProperties props;
    final UUID id = UUID.randomUUID();
    final UUID owner = UUID.randomUUID();
    static final String CFG = "cfg-it";

    @BeforeEach
    void open() {
        try {
            DriverManagerDataSource ds = new DriverManagerDataSource(
                    System.getenv().getOrDefault("TEST_DB_URL", "jdbc:postgresql://localhost:5432/irc"),
                    System.getenv().getOrDefault("DB_USERNAME", "khi"), System.getenv().getOrDefault("DB_PASSWORD", ""));
            ds.getConnection().close();
            tm = new DataSourceTransactionManager(ds);
            jdbc = new NamedParameterJdbcTemplate(ds);
            Integer n = jdbc.getJdbcTemplate().queryForObject(
                    "SELECT count(*) FROM information_schema.tables WHERE table_name IN ('media_images','media_image_variants','media_image_jobs')", Integer.class);
            Assumptions.assumeTrue(n != null && n == 3, "migration 010 not applied in this database");
            tx = tm.getTransaction(new DefaultTransactionDefinition());
            store = new ImageStore(jdbc);
            props = new ImageOptimizationProperties();
            props.setMode("SHADOW");
            results = new ImageResultService(store, props, mock(MediaRenditionRepository.class), mock(S3StorageService.class), new SimpleMeterRegistry());
            jdbc.update("INSERT INTO media_assets (id, owner_id, type, status, created_at) VALUES (:id, :o, 'IMAGE', 'READY', now())",
                    new MapSqlParameterSource("id", id).addValue("o", owner));
        } catch (java.sql.SQLException | org.springframework.jdbc.CannotGetJdbcConnectionException e) {
            Assumptions.abort("no local database: " + e.getMessage());
        }
    }

    @AfterEach
    void rollback() { if (tx != null) tm.rollback(tx); }

    private void enrol() {
        assertThat(store.create(id, owner, "POST_MEDIA", "UPLOAD", "originals/2026/12/x", "a".repeat(64), 1000L, "image/jpeg", null, 1, CFG, Status.UPLOADED)).isTrue();
        store.ensureJob(id, Lane.FAST, 1, CFG);
        store.ensureJob(id, Lane.ENHANCE, 1, CFG);
    }

    private Status status() { return store.find(id).orElseThrow().status(); }

    // ── images / CAS ─────────────────────────────────────────────────────────

    @Test @DisplayName("create() is idempotent: a second create leaves the first row untouched")
    void createIdempotent() {
        enrol();
        assertThat(store.create(id, owner, "AVATAR", "LEGACY_RENDITION", "other", null, 1L, "image/png", null, 9, "x", Status.FAILED)).isFalse();
        var r = store.find(id).orElseThrow();
        assertThat(r.surface()).isEqualTo("POST_MEDIA");
        assertThat(r.source()).isEqualTo("UPLOAD");
        assertThat(r.processingVersion()).isEqualTo(1);
    }

    @Test @DisplayName("cas() only moves a row that is currently in one of the allowed states, and stamps processed_at on terminal ones")
    void casSemantics() {
        enrol();
        assertThat(store.cas(id, EnumSet.of(Status.PROCESSING), Status.READY, null, null, 0)).isFalse();     // wrong 'from'
        assertThat(status()).isEqualTo(Status.UPLOADED);
        assertThat(store.cas(id, EnumSet.of(Status.UPLOADED), Status.PROCESSING, null, null, 0)).isTrue();
        assertThat(store.find(id).orElseThrow().processedAt()).isNull();
        assertThat(store.cas(id, EnumSet.of(Status.PROCESSING), Status.READY, null, null, 1)).isTrue();
        var r = store.find(id).orElseThrow();
        assertThat(r.processedAt()).isNotNull();
        assertThat(r.attempts()).isEqualTo(1);
    }

    @Test @DisplayName("bumpVersion() restarts the state machine — but never resurrects a REJECTED image")
    void bumpVersion() {
        enrol();
        store.cas(id, EnumSet.allOf(Status.class), Status.READY, null, null, 0);
        store.bumpVersion(id, 2, "newcfg");
        var r = store.find(id).orElseThrow();
        assertThat(r.status()).isEqualTo(Status.UPLOADED);
        assertThat(r.processingVersion()).isEqualTo(2);
        assertThat(r.configHash()).isEqualTo("newcfg");
        store.cas(id, EnumSet.allOf(Status.class), Status.REJECTED, "IMAGE_SVG_REJECTED", "no", 0);
        store.bumpVersion(id, 3, "again");
        assertThat(store.find(id).orElseThrow().processingVersion()).isEqualTo(2);
        assertThat(status()).isEqualTo(Status.REJECTED);
    }

    // ── jobs: exactly-once claim ─────────────────────────────────────────────

    @Test @DisplayName("§9.5 the claim is exactly-once: one winner, the duplicate delivery loses")
    void claimExactlyOnce() {
        enrol();
        assertThat(store.claim(id, Lane.FAST, 1, CFG, "w1", 180)).isTrue();
        assertThat(store.claim(id, Lane.FAST, 1, CFG, "w2", 180)).isFalse();
        assertThat(store.jobState(id, Lane.FAST, 1, CFG)).contains("CLAIMED");
        assertThat(store.claim(id, Lane.ENHANCE, 1, CFG, "w2", 180)).as("lanes are independent").isTrue();
    }

    @Test @DisplayName("a CLAIMED job whose worker crashed (claim older than the timeout) can be taken over")
    void expiredClaimIsTakenOver() {
        enrol();
        assertThat(store.claim(id, Lane.FAST, 1, CFG, "w1", 180)).isTrue();
        jdbc.update("UPDATE media_image_jobs SET claimed_at = now() - interval '1 hour' WHERE image_id = :id AND lane = 'FAST'", Map.of("id", id));
        assertThat(store.claim(id, Lane.FAST, 1, CFG, "w2", 180)).isTrue();
        assertThat(jdbc.queryForObject("SELECT claimed_by FROM media_image_jobs WHERE image_id = :id AND lane = 'FAST'", Map.of("id", id), String.class)).isEqualTo("w2");
    }

    @Test @DisplayName("DONE and REJECTED jobs are never re-claimed, however old")
    void doneIsFinal() {
        enrol();
        store.claim(id, Lane.FAST, 1, CFG, "w1", 180);
        store.finishJob(id, Lane.FAST, 1, CFG, "DONE", null);
        jdbc.update("UPDATE media_image_jobs SET claimed_at = now() - interval '1 day'", Map.of());
        assertThat(store.claim(id, Lane.FAST, 1, CFG, "w2", 1)).isFalse();
        store.finishJob(id, Lane.ENHANCE, 1, CFG, "REJECTED", "X");
        assertThat(store.claim(id, Lane.ENHANCE, 1, CFG, "w2", 1)).isFalse();
    }

    @Test @DisplayName("requeueJob() puts a job back to QUEUED and clears the claim so the redelivery can win")
    void requeueReleases() {
        enrol();
        store.claim(id, Lane.FAST, 1, CFG, "w1", 180);
        store.requeueJob(id, Lane.FAST, 1, CFG, "STORAGE_READ");
        assertThat(store.jobState(id, Lane.FAST, 1, CFG)).contains("QUEUED");
        assertThat(store.claim(id, Lane.FAST, 1, CFG, "w2", 180)).isTrue();
    }

    @Test @DisplayName("a job under a DIFFERENT config hash or version is a different job")
    void jobIdentity() {
        enrol();
        store.claim(id, Lane.FAST, 1, CFG, "w1", 180);
        assertThat(store.claim(id, Lane.FAST, 1, "other", "w2", 180)).isFalse();     // no such job
        assertThat(store.jobState(id, Lane.FAST, 2, CFG)).isEmpty();
    }

    // ── variants: natural-key upsert and aliases ─────────────────────────────

    @Test @DisplayName("the same variants stored twice leave exactly one row each (idempotent upsert)")
    void upsertIdempotent() {
        enrol();
        store.upsertVariants(id, 1, Lane.FAST, fastSet());
        store.upsertVariants(id, 1, Lane.FAST, fastSet());
        assertThat(store.variants(id, 1)).hasSize(fastSet().size());
    }

    @Test @DisplayName("an upsert with a changed result updates the row in place")
    void upsertUpdates() {
        enrol();
        store.upsertVariants(id, 1, Lane.FAST, List.of(variant("THUMB", "webp")));
        var changed = new ImageModel.VariantResult("THUMB", "webp", "image/webp", 150, 150, 999, 61, false, 4, "ssim", null, true, null, "images/x/v1/thumb.webp", 3);
        store.upsertVariants(id, 1, Lane.FAST, List.of(changed));
        var rows = store.variants(id, 1);
        assertThat(rows).hasSize(1);
        assertThat(rows.get(0).sizeBytes()).isEqualTo(999);
        assertThat(rows.get(0).noGain()).isTrue();
    }

    @Test @DisplayName("an alias row points at its owner's row and owns no storage key of its own in allKeys()")
    void aliasWiring() {
        enrol();
        store.upsertVariants(id, 1, Lane.FAST, List.of(variant("MEDIUM", "webp"), alias("LARGE", "MEDIUM", "webp")));
        var rows = store.variants(id, 1);
        var medium = rows.stream().filter(v -> v.variant().equals("MEDIUM")).findFirst().orElseThrow();
        var large = rows.stream().filter(v -> v.variant().equals("LARGE")).findFirst().orElseThrow();
        assertThat(large.aliasOfId()).isEqualTo(medium.id());
        assertThat(large.aliasOf()).isEqualTo("MEDIUM/webp");
        List<String> keys = store.allKeys(id);
        assertThat(keys).contains("images/x/v1/medium.webp", "originals/2026/12/x");
        assertThat(keys.stream().filter(k -> k.equals("images/x/v1/medium.webp"))).hasSize(1);   // deleted once, not twice
    }

    @Test @DisplayName("versions are independent: a new processing version keeps the old files and starts empty")
    void versionsIndependent() {
        enrol();
        store.upsertVariants(id, 1, Lane.FAST, fastSet());
        assertThat(store.variants(id, 2)).isEmpty();
        assertThat(store.variants(id, 1)).isNotEmpty();
    }

    // ── result flow end to end (real store) ──────────────────────────────────

    @Test @DisplayName("FAST then ENHANCE results: READY after FAST, stays READY after ENHANCE, both jobs DONE, no duplicate variants")
    void fullFlow() {
        enrol();
        store.claim(id, Lane.FAST, 1, CFG, "w1", 180);
        assertThat(results.apply(ok(id, "FAST", 1, CFG, fastSet()))).contains(Status.READY);
        assertThat(status()).isEqualTo(Status.READY);
        assertThat(store.jobState(id, Lane.FAST, 1, CFG)).contains("DONE");
        var a = store.find(id).orElseThrow();
        assertThat(a.width()).isEqualTo(1600);
        assertThat(a.placeholderType()).isEqualTo("thumbhash");
        assertThat(a.dominantColor()).isEqualTo("#002147");
        assertThat(a.phash()).isEqualTo(42L);

        store.claim(id, Lane.ENHANCE, 1, CFG, "w1", 180);
        assertThat(results.apply(ok(id, "ENHANCE", 1, CFG, enhanceSet()))).contains(Status.READY);
        assertThat(store.variants(id, 1)).hasSize(fastSet().size() + enhanceSet().size());
        assertThat(results.apply(ok(id, "ENHANCE", 1, CFG, enhanceSet()))).contains(Status.READY);      // duplicate delivery
        assertThat(store.variants(id, 1)).hasSize(fastSet().size() + enhanceSet().size());
    }

    @Test @DisplayName("a stale (older-version) result writes nothing after the image moved to a new version")
    void staleResultAfterBump() {
        enrol();
        store.bumpVersion(id, 2, "v2cfg");
        assertThat(results.apply(ok(id, "FAST", 1, CFG, fastSet()))).isEmpty();
        assertThat(store.variants(id, 1)).isEmpty();
        assertThat(status()).isEqualTo(Status.UPLOADED);
    }

    @Test @DisplayName("RETRY result → job QUEUED again (claimable); REJECTED → terminal, later results ignored")
    void retryThenReject() {
        enrol();
        store.claim(id, Lane.FAST, 1, CFG, "w1", 180);
        results.apply(withStatus(id, "FAST", 1, CFG, "RETRY", "STORAGE_READ"));
        assertThat(store.jobState(id, Lane.FAST, 1, CFG)).contains("QUEUED");
        assertThat(store.claim(id, Lane.FAST, 1, CFG, "w2", 180)).isTrue();

        assertThat(results.apply(withStatus(id, "FAST", 1, CFG, "REJECTED", "IMAGE_POLYGLOT"))).contains(Status.REJECTED);
        var r = store.find(id).orElseThrow();
        assertThat(r.status()).isEqualTo(Status.REJECTED);
        assertThat(r.errorCode()).isEqualTo("IMAGE_POLYGLOT");
        assertThat(store.jobState(id, Lane.ENHANCE, 1, CFG)).contains("REJECTED");
        assertThat(results.apply(ok(id, "FAST", 1, CFG, fastSet()))).isEmpty();                          // terminal
        assertThat(status()).isEqualTo(Status.REJECTED);
    }

    @Test @DisplayName("FAILED on the FAST lane with nothing displayable → FAILED with the code; the job is closed as FAILED")
    void failedPath() {
        enrol();
        store.claim(id, Lane.FAST, 1, CFG, "w1", 180);
        assertThat(results.apply(withStatus(id, "FAST", 1, CFG, "FAILED", "STORAGE_WRITE"))).contains(Status.FAILED);
        assertThat(store.find(id).orElseThrow().errorCode()).isEqualTo("STORAGE_WRITE");
        assertThat(store.jobState(id, Lane.FAST, 1, CFG)).contains("FAILED");
    }

    // ── sweeper against the real store ───────────────────────────────────────

    @Test @DisplayName("stuck(): only unfinished images older than the threshold are returned")
    void stuckQuery() {
        enrol();
        assertThat(store.stuck(20, 50)).extracting(ImageStore.ImageRow::id).doesNotContain(id);          // fresh
        jdbc.update("UPDATE media_images SET updated_at = now() - interval '2 hours' WHERE id = :id", Map.of("id", id));
        assertThat(store.stuck(20, 50)).extracting(ImageStore.ImageRow::id).contains(id);
        store.cas(id, EnumSet.allOf(Status.class), Status.READY, null, null, 0);
        jdbc.update("UPDATE media_images SET updated_at = now() - interval '2 hours' WHERE id = :id", Map.of("id", id));
        assertThat(store.stuck(20, 50)).extracting(ImageStore.ImageRow::id).doesNotContain(id);          // finished
    }

    @Test @DisplayName("placeholders(): only images whose worker produced one; empty input costs nothing")
    void placeholders() {
        enrol();
        assertThat(store.placeholders(List.of(id))).isEmpty();                    // no analysis yet
        assertThat(store.placeholders(List.of())).isEmpty();
        store.setAnalysis(id, ok(id, "FAST", 1, CFG, fastSet()).analysis());
        var p = store.placeholders(List.of(id, UUID.randomUUID())).get(id);
        assertThat(p.type()).isEqualTo("thumbhash");
        assertThat(p.value()).isEqualTo("AAAA");
        assertThat(p.dominantColor()).isEqualTo("#002147");
    }

    @Test @DisplayName("countByStatus() reflects the rows (admin stats)")
    void counts() {
        enrol();
        assertThat(store.countByStatus().get("UPLOADED")).isGreaterThanOrEqualTo(1L);
    }
}
