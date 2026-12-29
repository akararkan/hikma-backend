package ak.dev.nibras.app.create.draft;

import ak.dev.nibras.app.common.exception.AppException;
import ak.dev.nibras.app.common.exception.BadRequestException;
import ak.dev.nibras.app.create.CreateProperties;
import ak.dev.nibras.app.create.settings.CreatePreferencesService;
import ak.dev.nibras.app.create.settings.CreatePreferencesService.Prefs;
import ak.dev.nibras.app.create.settings.CreatePreferencesService.PrefsUpdate;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.DefaultTransactionDefinition;

import java.time.Instant;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Drafts and per-user create preferences against the LOCAL development database, in ONE transaction that is always rolled back.
 * Skipped when the database or migration 025 is absent.
 */
class DraftServiceIT {

    DataSourceTransactionManager tm;
    TransactionStatus tx;
    NamedParameterJdbcTemplate jdbc;
    DraftService drafts;
    DraftStore store;
    CreateProperties props = new CreateProperties();
    CreatePreferencesService prefs;
    final ObjectMapper json = new ObjectMapper().findAndRegisterModules();
    final UUID me = UUID.randomUUID(), other = UUID.randomUUID();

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
                    "SELECT count(*) FROM information_schema.tables WHERE table_name IN ('post_drafts','user_create_preferences','create_analytics_events')", Integer.class);
            Assumptions.assumeTrue(n != null && n == 3, "migration 025 not applied in this database");
            tx = tm.getTransaction(new DefaultTransactionDefinition());
        } catch (java.sql.SQLException | org.springframework.jdbc.CannotGetJdbcConnectionException e) {
            Assumptions.abort("no local database: " + e.getMessage());
        }
        store = new DraftStore(jdbc);
        drafts = new DraftService(store, props, json);
        prefs = new CreatePreferencesService(jdbc);
    }

    @AfterEach
    void rollback() { if (tx != null) tm.rollback(tx); }

    private DraftService.DraftBody body(String kind, String caption) throws Exception {
        JsonNode data = json.readTree("{\"caption\":" + json.writeValueAsString(caption) + ",\"items\":[{\"localUri\":\"file:///x.jpg\",\"fitMode\":\"FIT\"}]}");
        return new DraftService.DraftBody(kind, data);
    }

    // ── drafts ───────────────────────────────────────────────────────────────

    @Test
    void aDraftIsSavedReadBackAndReplacedUnderTheClientsOwnId() throws Exception {
        UUID id = UUID.randomUUID();
        DraftService.DraftView v1 = drafts.put(me, id, body("POST", "first"));
        assertThat(v1.id()).isEqualTo(id);
        assertThat(v1.kind()).isEqualTo("POST");
        assertThat(v1.data().get("caption").asText()).isEqualTo("first");
        Instant firstSaved = v1.updatedAt();

        DraftService.DraftView v2 = drafts.put(me, id, body("POST", "second"));          // replace, same id
        assertThat(drafts.get(me, id).data().get("caption").asText()).isEqualTo("second");
        assertThat(v2.updatedAt()).isAfterOrEqualTo(firstSaved);
        assertThat(store.count(me)).isEqualTo(1);
    }

    @Test
    void textInEveryScriptSurvivesTheRoundTrip() throws Exception {
        UUID id = UUID.randomUUID();
        String caption = "ئەمە وێنەیەکی جوانە #قەڵا — صورة جميلة 😀 \"quotes\" \\ tab\t";
        drafts.put(me, id, body("POST", caption));
        assertThat(drafts.get(me, id).data().get("caption").asText()).isEqualTo(caption);
    }

    @Test
    void draftsAreListedNewestFirstWithFiltersAndPaging() throws Exception {
        UUID a = UUID.randomUUID(), b = UUID.randomUUID(), c = UUID.randomUUID();
        drafts.put(me, a, body("POST", "a"));
        drafts.put(me, b, body("REEL", "b"));
        drafts.put(me, c, body("STORY", "c"));
        jdbc.update("UPDATE post_drafts SET updated_at = now() - interval '3 minutes' WHERE id = :id", new MapSqlParameterSource("id", a));
        jdbc.update("UPDATE post_drafts SET updated_at = now() - interval '2 minutes' WHERE id = :id", new MapSqlParameterSource("id", b));
        jdbc.update("UPDATE post_drafts SET updated_at = now() - interval '1 minutes' WHERE id = :id", new MapSqlParameterSource("id", c));
        assertThat(drafts.list(me, null, null, 20).items()).extracting(DraftService.DraftView::id).containsExactly(c, b, a);
        assertThat(drafts.list(me, "reel", null, 20).items()).extracting(DraftService.DraftView::id).containsExactly(b);
        DraftService.DraftPage first = drafts.list(me, null, null, 2);
        assertThat(first.items()).hasSize(2);
        assertThat(first.nextCursor()).isNotNull();
        assertThat(drafts.list(me, null, first.nextCursor(), 2).items()).extracting(DraftService.DraftView::id).containsExactly(a);
        assertThatThrownBy(() -> drafts.list(me, null, "yesterday", 20)).extracting(t -> ((AppException) t).getErrorCode()).isEqualTo("INVALID_CURSOR");
    }

    @Test
    void anotherUsersDraftIsInvisibleUntouchableAndUndeletable() throws Exception {
        UUID id = UUID.randomUUID();
        drafts.put(me, id, body("POST", "mine"));
        assertThatThrownBy(() -> drafts.get(other, id)).extracting(t -> ((AppException) t).getErrorCode()).isEqualTo("DRAFT_NOT_FOUND");
        assertThatThrownBy(() -> drafts.put(other, id, body("POST", "hijack"))).isInstanceOf(AppException.class);          // never overwritten
        drafts.delete(other, id);                                                                                              // never deleted
        assertThat(drafts.get(me, id).data().get("caption").asText()).isEqualTo("mine");
        assertThat(drafts.list(other, null, null, 20).items()).isEmpty();
    }

    @Test
    void deletingIsIdempotent() throws Exception {
        UUID id = UUID.randomUUID();
        drafts.put(me, id, body("POST", "x"));
        drafts.delete(me, id);
        drafts.delete(me, id);
        drafts.delete(me, UUID.randomUUID());
        assertThatThrownBy(() -> drafts.get(me, id)).isInstanceOf(AppException.class);
    }

    @Test
    void deleteAllRemovesOnlyMyDrafts() throws Exception {
        drafts.put(me, UUID.randomUUID(), body("POST", "1"));
        drafts.put(me, UUID.randomUUID(), body("REEL", "2"));
        UUID theirs = UUID.randomUUID();
        drafts.put(other, theirs, body("POST", "theirs"));
        assertThat(drafts.deleteAll(me)).isEqualTo(2);
        assertThat(store.count(me)).isZero();
        assertThat(drafts.get(other, theirs)).isNotNull();
    }

    @Test
    void theKindMustBePostReelOrStoryAndTheDataAnObject() throws Exception {
        assertThatThrownBy(() -> drafts.put(me, UUID.randomUUID(), body("HIGHLIGHT", "x"))).extracting(t -> ((BadRequestException) t).getErrorCode()).isEqualTo("INVALID_KIND");
        assertThatThrownBy(() -> drafts.put(me, UUID.randomUUID(), new DraftService.DraftBody("POST", json.readTree("[1,2]")))).isInstanceOf(BadRequestException.class);
        assertThatThrownBy(() -> drafts.put(me, UUID.randomUUID(), new DraftService.DraftBody("POST", null))).isInstanceOf(BadRequestException.class);
        assertThatThrownBy(() -> drafts.put(me, UUID.randomUUID(), null)).isInstanceOf(BadRequestException.class);
    }

    @Test
    void aDraftOverSixtyFourKiBIsRefusedWith413() throws Exception {
        props.getLimits().setMaxDraftBytes(200);
        assertThatThrownBy(() -> drafts.put(me, UUID.randomUUID(), body("POST", "x".repeat(500))))
                .isInstanceOfSatisfying(AppException.class, e -> {
                    assertThat(e.getErrorCode()).isEqualTo("DRAFT_TOO_LARGE");
                    assertThat(e.getStatus().value()).isEqualTo(413);
                });
        assertThat(store.count(me)).isZero();
    }

    @Test
    void thereIsALimitOnHowManyDraftsOneUserKeepsAndNothingIsDeletedSilently() throws Exception {
        props.getLimits().setMaxDrafts(2);
        UUID keep = UUID.randomUUID();
        drafts.put(me, keep, body("POST", "1"));
        drafts.put(me, UUID.randomUUID(), body("POST", "2"));
        assertThatThrownBy(() -> drafts.put(me, UUID.randomUUID(), body("POST", "3"))).extracting(t -> ((AppException) t).getErrorCode()).isEqualTo("TOO_MANY_DRAFTS");
        drafts.put(me, keep, body("POST", "1 edited"));          // replacing an existing draft is always allowed
        assertThat(store.count(me)).isEqualTo(2);
    }

    @Test
    void retentionRemovesOnlyStaleDrafts() throws Exception {
        UUID old = UUID.randomUUID(), fresh = UUID.randomUUID();
        drafts.put(me, old, body("POST", "old"));
        drafts.put(me, fresh, body("POST", "fresh"));
        jdbc.update("UPDATE post_drafts SET updated_at = now() - interval '300 days' WHERE id = :id", new MapSqlParameterSource("id", old));
        assertThat(store.deleteOlderThan(Instant.now().minusSeconds(180L * 86400))).isEqualTo(1);
        assertThat(store.find(me, old)).isEmpty();
        assertThat(store.find(me, fresh)).isPresent();
    }

    // ── preferences ──────────────────────────────────────────────────────────

    @Test
    void preferencesStartAtTheDefaultsAndWifiOnlyIsOffByDefault() {
        Prefs p = prefs.get(me);
        assertThat(p.uploadOnWifiOnly()).isFalse();
        assertThat(p.backgroundUpload()).isTrue();
        assertThat(p.defaultFrameMode()).isEqualTo("FIRST");
        assertThat(p.allowDownloadDefault()).isFalse();          // downloads are off by default (owner decision)
    }

    @Test
    void aPartialUpdateChangesOnlyWhatWasSent() {
        prefs.put(me, new PrefsUpdate(true, null, null, null));
        prefs.put(me, new PrefsUpdate(null, false, "square", null));          // case-insensitive
        Prefs p = prefs.get(me);
        assertThat(p.uploadOnWifiOnly()).isTrue();
        assertThat(p.backgroundUpload()).isFalse();
        assertThat(p.defaultFrameMode()).isEqualTo("SQUARE");
        assertThat(p.allowDownloadDefault()).isFalse();
        assertThat(prefs.get(other)).isEqualTo(Prefs.defaults());          // one user's choice never becomes another's
    }

    @Test
    void anUnknownFrameModeIsRefused() {
        assertThatThrownBy(() -> prefs.put(me, new PrefsUpdate(null, null, "HUGE", null))).isInstanceOf(BadRequestException.class);
        assertThat(prefs.get(me).defaultFrameMode()).isEqualTo("FIRST");
    }

    @Test
    void erasingPreferencesRestoresTheDefaults() {
        prefs.put(me, new PrefsUpdate(true, false, "LANDSCAPE", true));
        prefs.erase(me);
        assertThat(prefs.get(me)).isEqualTo(Prefs.defaults());
    }

    // ── analytics rows ───────────────────────────────────────────────────────

    @Test
    void analyticsRowsCarryNoUserAndAgeOut() throws Exception {
        var analytics = new ak.dev.nibras.app.create.CreateAnalytics(jdbc, json, new io.micrometer.core.instrument.simple.SimpleMeterRegistry());
        assertThat(analytics.record("layout_option_chosen", json.readTree("{\"option\":\"FILL\",\"nested\":{\"x\":1}}"))).isTrue();
        assertThat(analytics.record("not_allowed", json.readTree("{}"))).isFalse();
        Integer cols = jdbc.getJdbcTemplate().queryForObject(
                "SELECT count(*) FROM information_schema.columns WHERE table_name = 'create_analytics_events' AND column_name IN ('user_id','owner_id','user_hash')", Integer.class);
        assertThat(cols).isZero();          // there is nowhere to put a person
        String props = jdbc.getJdbcTemplate().queryForObject("SELECT props::text FROM create_analytics_events ORDER BY id DESC LIMIT 1", String.class);
        assertThat(props).contains("FILL").doesNotContain("nested");
        jdbc.update("UPDATE create_analytics_events SET created_at = now() - interval '200 days'", new MapSqlParameterSource());
        assertThat(analytics.deleteOlderThan(Instant.now().minusSeconds(90L * 86400))).isGreaterThanOrEqualTo(1);
    }
}
