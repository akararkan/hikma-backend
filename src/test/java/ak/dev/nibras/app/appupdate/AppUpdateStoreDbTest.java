package ak.dev.nibras.app.appupdate;

import ak.dev.nibras.app.appupdate.AppUpdateTestSupport.MapKv;
import ak.dev.nibras.app.appupdate.AppVersions.NextMin;
import ak.dev.nibras.app.appupdate.AppVersions.VersionPolicy;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The JDBC store and the service against a REAL PostgreSQL that already has change set 043 (the arrays, jsonb, upsert and audit statements).
 * It is SKIPPED unless {@code NIBRAS_UPDATE_TEST_DB} names a throwaway database (its name must contain test, tmp, scratch or throwaway; the development
 * database {@code irc} is refused). It writes only to the platform {@code ios} of that database and removes its rows afterwards.
 *
 * <pre>NIBRAS_UPDATE_TEST_DB=nibras_update_test_copy mvn -o -q test -Dtest=AppUpdateStoreDbTest</pre>
 */
class AppUpdateStoreDbTest {

    private NamedParameterJdbcTemplate jdbc;
    private VersionPolicyStore store;
    private VersionPolicyService service;
    private final MapKv kv = new MapKv();

    @BeforeEach
    void connect() {
        String db = System.getenv("NIBRAS_UPDATE_TEST_DB");
        Assumptions.assumeTrue(db != null && Pattern.compile("test|tmp|scratch|throwaway").matcher(db).find() && !db.equals("irc"),
                "set NIBRAS_UPDATE_TEST_DB to a throwaway database with change set 043 to run this test");
        DriverManagerDataSource ds = new DriverManagerDataSource("jdbc:postgresql://localhost:5432/" + db, System.getProperty("user.name"), "");
        jdbc = new NamedParameterJdbcTemplate(ds);
        store = new VersionPolicyStore(jdbc);
        service = new VersionPolicyService(store, new VersionPolicyCache(store, kv));
        clean();
    }

    @AfterEach
    void clean() {
        if (jdbc == null) return;
        jdbc.getJdbcOperations().update("DELETE FROM app_version_policy WHERE platform = 'ios'");
        jdbc.getJdbcOperations().update("DELETE FROM app_version_policy_audit WHERE platform = 'ios'");
    }

    private static Map<String, Object> body(String latest, String min) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("platform", "ios");
        m.put("latest", latest);
        m.put("minSupported", min);
        m.put("rolloutPercent", 25);
        m.put("blocked", List.of("1.6.0", "1.7.0"));
        m.put("nextMin", Map.of("version", "1.8.0", "after", 1_799_755_200_000L));
        m.put("minOs", "15.1");
        m.put("requireVersionHeader", true);
        m.put("notes", Map.of("en", List.of("Faster reels", "  Fixes  "), "ckb", List.of("x")));
        return m;
    }

    @Test
    void saveWritesTheRowTheAuditLineAndEvictsTheCache() throws Exception {
        assertThat(store.find("ios")).isEmpty();
        kv.data.put("app:version-policy:ios", "-");                      // an old "no row" answer sitting in Redis
        String saved = service.save("ios", body("2.0.0", "1.5.0"), "release-admin");
        assertThat(kv.data).as("evicted").doesNotContainKey("app:version-policy:ios");

        VersionPolicy p = store.find("ios").orElseThrow();
        assertThat(PolicyJson.toJson(p)).isEqualTo(saved);
        assertThat(p.blocked()).containsExactly("1.6.0", "1.7.0");
        assertThat(p.nextMin()).isEqualTo(new NextMin("1.8.0", 1_799_755_200_000L));
        assertThat(p.minOs()).isEqualTo("15.1");
        assertThat(p.rolloutPercent()).isEqualTo(25);
        assertThat(p.requireVersionHeader()).isTrue();
        assertThat(p.notes().get("en")).containsExactly("Faster reels", "Fixes");
        assertThat(jdbc.getJdbcOperations().queryForObject("SELECT updated_by FROM app_version_policy WHERE platform = 'ios'", String.class)).isEqualTo("release-admin");

        // a second write: the audit keeps who, before and after
        Map<String, Object> second = body("2.1.0", "1.8.0");
        second.put("blocked", List.of());
        second.put("nextMin", null);
        service.save("ios", second, "other-admin");
        List<VersionPolicyStore.AuditRow> audit = store.audit("ios", 50);
        assertThat(audit).hasSize(2);
        assertThat(audit.get(0).changedBy()).isEqualTo("other-admin");
        Map<?, ?> before = (Map<?, ?>) PolicyJson.parseAny(audit.get(0).before()), after = (Map<?, ?>) PolicyJson.parseAny(audit.get(0).after());
        assertThat(before.get("latest")).isEqualTo("2.0.0");
        assertThat(before.get("blocked")).isEqualTo(List.of("1.6.0", "1.7.0"));
        assertThat(after.get("latest")).isEqualTo("2.1.0");
        assertThat(after.get("blocked")).isEqualTo(List.of());
        assertThat(after.get("nextMin")).isNull();
        assertThat(audit.get(1).changedBy()).isEqualTo("release-admin");
        assertThat(audit.get(1).before()).as("the first write has no before").isNull();
        assertThat(audit.get(1).changedAt()).isNotNull();
        assertThat(service.auditJson("ios", 1)).startsWith("[{\"id\":").contains("\"changedBy\":\"other-admin\"");
        assertThat(store.audit("ios", 1)).hasSize(1);
    }

    @Test
    void anInvalidPolicyWritesNothing() {
        Map<String, Object> bad = body("2.0.0", "2.0.1");
        assertThatThrownBy(() -> service.save("ios", bad, "x")).isInstanceOf(InvalidPolicyException.class).hasMessageContaining("min_above_latest");
        assertThat(store.find("ios")).isEmpty();
        assertThat(store.audit("ios", 10)).isEmpty();
    }

    @Test
    void theTableConstraintsBackTheRulesUp() {
        assertThatThrownBy(() -> jdbc.getJdbcOperations().update("INSERT INTO app_version_policy (platform, latest, min_supported, updated_by) VALUES ('ios', '01.2', '1.0', 'x')"))
                .hasMessageContaining("avp_latest");
        assertThat(store.find("ios")).isEmpty();
    }
}
