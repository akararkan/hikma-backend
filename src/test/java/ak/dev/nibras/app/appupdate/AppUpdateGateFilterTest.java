package ak.dev.nibras.app.appupdate;

import ak.dev.nibras.app.appupdate.AppUpdateTestSupport.MapKv;
import ak.dev.nibras.app.appupdate.AppUpdateTestSupport.MutableClock;
import ak.dev.nibras.app.appupdate.AppVersions.NextMin;
import ak.dev.nibras.app.appupdate.AppVersions.VersionPolicy;
import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static ak.dev.nibras.app.appupdate.AppUpdateTestSupport.NOW;
import static ak.dev.nibras.app.appupdate.AppUpdateTestSupport.policy;
import static ak.dev.nibras.app.appupdate.AppUpdateTestSupport.with;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * AC4: the 426 gate answers every row of BRIEF section 5.6 (the matrix), the flag off means no 426 at all, an exception inside means allow, and only
 * counts are logged. The filter is exercised with the real policy cache on a fake store and a fake Redis.
 */
class AppUpdateGateFilterTest {

    private VersionPolicyStore store;
    private MapKv kv;
    private MutableClock clock;
    private final ListAppender<ILoggingEvent> logs = new ListAppender<>();
    private Logger gateLogger;

    @BeforeEach
    void setUp() {
        store = mock(VersionPolicyStore.class);
        kv = new MapKv();
        clock = new MutableClock(NOW);
        kv.clock = clock;
        gateLogger = (Logger) LoggerFactory.getLogger("ak.dev.nibras.app.appupdate");
        gateLogger.setLevel(Level.DEBUG);
        logs.start();
        gateLogger.addAppender(logs);
    }

    @AfterEach
    void tearDown() {
        gateLogger.detachAppender(logs);
        logs.stop();
    }

    private AppVersionGateFilter filter(boolean enabled) {
        return new AppVersionGateFilter(new VersionPolicyCache(store, kv, clock), clock, enabled);
    }

    private void policyFor(VersionPolicy p) {
        when(store.find(p.platform())).thenReturn(Optional.of(p));
    }

    private record Result(MockHttpServletResponse res, MockFilterChain chain, boolean passed) { }

    private Result call(AppVersionGateFilter f, String path, String platform, String version) throws Exception {
        MockHttpServletRequest req = new MockHttpServletRequest("GET", path);
        req.setRemoteAddr("203.0.113.9");
        if (platform != null) req.addHeader("X-App-Platform", platform);
        if (version != null) req.addHeader("X-App-Version", version);
        MockHttpServletResponse res = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();
        f.doFilter(req, res, chain);
        return new Result(res, chain, chain.getRequest() != null);
    }

    private void assert426(Result r, String minVersion) throws Exception {
        assertThat(r.passed()).as("the request must not reach the application").isFalse();
        assertThat(r.res().getStatus()).isEqualTo(426);
        assertThat(r.res().getContentAsString()).isEqualTo("{\"code\":\"upgrade_required\",\"minVersion\":\"" + minVersion + "\"}");
        assertThat(r.res().getHeader("X-Min-App-Version")).isEqualTo(minVersion);
        assertThat(r.res().getHeader("Cache-Control")).isEqualTo("no-store");
        assertThat(r.res().getContentType()).startsWith("application/json");
    }

    private void assertPassed(Result r) {
        assertThat(r.passed()).as("the request must reach the application").isTrue();
        assertThat(r.res().getStatus()).isEqualTo(200);
    }

    private static final String API = "/api/v1/posts/feed";

    // ───────── the matrix of section 5.6 ─────────

    @Test
    void belowTheMinimumIsRefusedWithThatMinimum() throws Exception {
        policyFor(policy("android", "2.0.0", "1.5.0"));
        AppVersionGateFilter f = filter(true);
        assert426(call(f, API, "android", "1.4.9"), "1.5.0");
        assertPassed(call(f, API, "android", "1.5.0"));
        assertPassed(call(f, API, "android", "2.0.0"));
        assertPassed(call(f, API, "android", "3.0.0"));
        assertThat(f.refusedCount()).isEqualTo(1);
    }

    @Test
    void aBlockedVersionIsRefusedWithTheLatestEvenAboveTheMinimum() throws Exception {
        policyFor(with(policy("ios", "2.0.0", "1.5.0"), null, List.of("1.6.0"), null, false));
        AppVersionGateFilter f = filter(true);
        assert426(call(f, API, "ios", "1.6.0"), "2.0.0");
        assertPassed(call(f, API, "ios", "1.7.0"));
        assertPassed(call(f, API, "ios", "1.5.9"));
    }

    @Test
    void anActiveNextMinIsTheMinimumAndAFutureOneIsNot() throws Exception {
        policyFor(with(policy("android", "2.0.0", "1.5.0"), null, List.of(), new NextMin("1.8.0", NOW), false));
        AppVersionGateFilter f = filter(true);
        assert426(call(f, API, "android", "1.7.0"), "1.8.0");
        assertPassed(call(f, API, "android", "1.8.0"));
        // not active yet: one millisecond ahead
        clock.advance(-1);
        f = filter(true);
        policyFor(with(policy("android", "2.0.0", "1.5.0"), null, List.of(), new NextMin("1.8.0", NOW), false));
        assertPassed(call(f, API, "android", "1.7.0"));
        assert426(call(f, API, "android", "1.4.0"), "1.5.0");
    }

    @Test
    void noVersionHeaderIsAllowedWhileTheFlagOfThePolicyIsOffAndRefusedWhenOn() throws Exception {
        policyFor(policy("android", "2.0.0", "1.5.0"));
        assertPassed(call(filter(true), API, "android", null));
        policyFor(with(policy("android", "2.0.0", "1.5.0"), null, List.of(), null, true));
        clock.advance(61_000);                                   // past the 30 second copy and the 60 second Redis key
        assert426(call(filter(true), API, "android", null), "1.5.0");
    }

    @Test
    void aVersionWithABuildSuffixCountsAsNoHeader() throws Exception {
        policyFor(policy("android", "2.1.0", "1.5.0"));
        AppVersionGateFilter f = filter(true);
        assertPassed(call(f, API, "android", "2.1.0+412"));
        assertPassed(call(f, API, "android", "1.0.0+1"));         // would be below the minimum, but it is not a clean version: no header
        for (String junk : new String[]{"", " ", "x", "1.2.3.4.5", "01.2", "1.2 (3)", "2.1.0-beta"}) assertPassed(call(f, API, "android", junk));
        policyFor(with(policy("android", "2.1.0", "1.5.0"), null, List.of(), null, true));
        clock.advance(61_000);
        assert426(call(f, API, "android", "2.1.0+412"), "1.5.0");
    }

    @Test
    void webAndRequestsWithoutAPlatformAreNeverGated() throws Exception {
        policyFor(policy("android", "2.0.0", "1.5.0"));
        policyFor(policy("ios", "2.0.0", "1.5.0"));
        AppVersionGateFilter f = filter(true);
        assertPassed(call(f, API, "web", "0.0.1"));
        assertPassed(call(f, API, null, "0.0.1"));
        assertPassed(call(f, API, "windows", "0.0.1"));
        assertPassed(call(f, API, "IOS", "0.0.1"));
        assertPassed(call(f, API, "", "0.0.1"));
    }

    @Test
    void thePolicyEndpointTheAdminPolicyRoutesAndHealthChecksAreNeverGated() throws Exception {
        policyFor(policy("android", "2.0.0", "1.5.0"));
        AppVersionGateFilter f = filter(true);
        assertPassed(call(f, "/api/v1/app/version-policy", "android", "1.0.0"));
        assertPassed(call(f, "/api/v1/admin/app/version-policy/android", "android", "1.0.0"));
        assertPassed(call(f, "/api/v1/admin/app/version-policy/android/audit", "android", "1.0.0"));
        assertPassed(call(f, "/actuator/health", "android", "1.0.0"));
        assertPassed(call(f, "/health", "android", "1.0.0"));
        assertPassed(call(f, "/ws", "android", "1.0.0"));
        assertPassed(call(f, "/", "android", "1.0.0"));
        assert426(call(f, "/api/v1/app/config", "android", "1.0.0"), "1.5.0");               // the sibling is gated: only the exact paths are exempt
        assert426(call(f, "/api/v1/app/version-policy-x", "android", "1.0.0"), "1.5.0");
        assert426(call(f, "/api/v1/admin/app/other", "android", "1.0.0"), "1.5.0");
    }

    @Test
    void thePublicGuestPrefixIsGatedLikeEverythingElseForNativeApps() throws Exception {
        policyFor(policy("ios", "2.0.0", "1.5.0"));
        AppVersionGateFilter f = filter(true);
        assert426(call(f, "/api/v1/public/posts", "ios", "1.0.0"), "1.5.0");
        assertPassed(call(f, "/api/v1/public/posts", null, null));                              // a guest browser sends no header
        assertPassed(call(f, "/api/v1/public/posts", "ios", "1.5.0"));
    }

    @Test
    void preflightRequestsAreNeverGated() throws Exception {
        policyFor(policy("android", "2.0.0", "1.5.0"));
        MockHttpServletRequest req = new MockHttpServletRequest("OPTIONS", API);
        req.addHeader("X-App-Platform", "android");
        req.addHeader("X-App-Version", "1.0.0");
        MockHttpServletResponse res = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();
        filter(true).doFilter(req, res, chain);
        assertThat(chain.getRequest()).isNotNull();
        assertThat(res.getStatus()).isEqualTo(200);
    }

    @Test
    void aMissingPolicyIsAllowed() throws Exception {
        when(store.find(anyString())).thenReturn(Optional.empty());
        assertPassed(call(filter(true), API, "android", "0.0.1"));
        assertPassed(call(filter(true), API, "ios", null));
    }

    @Test
    void eachPlatformUsesItsOwnPolicy() throws Exception {
        policyFor(policy("android", "2.0.0", "1.5.0"));
        policyFor(policy("ios", "3.0.0", "2.5.0"));
        AppVersionGateFilter f = filter(true);
        assert426(call(f, API, "ios", "2.0.0"), "2.5.0");
        assertPassed(call(f, API, "android", "2.0.0"));
    }

    // ───────── the flag and the failure mode ─────────

    @Test
    void withTheFlagOffNothingIsEverRefusedAndNothingIsRead() throws Exception {
        policyFor(with(policy("android", "2.0.0", "1.5.0"), null, List.of("1.6.0"), new NextMin("1.8.0", 0), true));
        AppVersionGateFilter f = filter(false);
        for (String v : new String[]{"0.0.1", "1.4.9", "1.6.0", "1.7.0", null, "x"}) assertPassed(call(f, API, "android", v));
        assertThat(f.refusedCount()).isZero();
        org.mockito.Mockito.verifyNoInteractions(store);
        assertThat(kv.keysTouched).isEmpty();
    }

    @Test
    void anExceptionInsideTheGateMeansAllow() throws Exception {
        when(store.find(anyString())).thenThrow(new IllegalStateException("database down"));
        AppVersionGateFilter f = filter(true);
        assertPassed(call(f, API, "android", "0.0.1"));
        assertThat(f.errorCount()).isEqualTo(1);
        assertThat(f.refusedCount()).isZero();
    }

    @Test
    void aBrokenPolicyInsideTheGateMeansAllow() throws Exception {
        VersionPolicy broken = new VersionPolicy("android", "2.0.0", null, "not-a-version", List.of(), null, null, 100, false, Map.of());
        policyFor(broken);                                            // the cache itself refuses it (parsePolicy), so nobody is gated by it
        assertPassed(call(filter(true), API, "android", "0.0.1"));
        // and the gate itself, handed a bad policy directly, throws: the filter's catch is the second line of defence
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> AppVersions.serverGate("1.0.0", broken, NOW)).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void redisDownStillGatesFromTheDatabase() throws Exception {
        policyFor(policy("android", "2.0.0", "1.5.0"));
        kv.down = true;
        assert426(call(filter(true), API, "android", "1.0.0"), "1.5.0");
    }

    @Test
    void thePolicyIsCopiedInMemoryFor30SecondsThenReadAgain() throws Exception {
        policyFor(policy("android", "2.0.0", "1.5.0"));
        AppVersionGateFilter f = filter(true);
        assert426(call(f, API, "android", "1.0.0"), "1.5.0");
        policyFor(policy("android", "2.0.0", "1.0.0"));                // "stop everything" in the database; Redis and memory still hold the old one
        kv.data.clear();
        assert426(call(f, API, "android", "1.0.0"), "1.5.0");         // inside the 30 seconds
        clock.advance(29_000);
        assert426(call(f, API, "android", "1.0.0"), "1.5.0");
        clock.advance(2_000);
        assertPassed(call(f, API, "android", "1.0.0"));
    }

    // ───────── privacy ─────────

    @Test
    void logsCountOnlyNeverAVersionAnAddressOrAUser() throws Exception {
        policyFor(policy("android", "2.0.0", "1.5.0"));
        AppVersionGateFilter f = filter(true);
        assert426(call(f, API, "android", "1.0.0"), "1.5.0");
        clock.advance(61_000);
        assert426(call(f, API, "android", "1.1.1"), "1.5.0");
        assertThat(logs.list).isNotEmpty();
        for (ILoggingEvent e : logs.list) {
            String line = e.getFormattedMessage();
            assertThat(line).doesNotContain("1.0.0").doesNotContain("1.1.1").doesNotContain("203.0.113.9").doesNotContain("android");
        }
        assertThat(logs.list.stream().map(ILoggingEvent::getFormattedMessage)).anyMatch(m -> m.contains("2 refused"));
    }
}
