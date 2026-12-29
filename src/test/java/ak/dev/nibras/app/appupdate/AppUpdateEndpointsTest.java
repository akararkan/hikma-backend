package ak.dev.nibras.app.appupdate;

import ak.dev.nibras.app.appupdate.AppUpdateTestSupport.MapKv;
import ak.dev.nibras.app.appupdate.AppUpdateTestSupport.MutableClock;
import ak.dev.nibras.app.appupdate.AppVersions.VersionPolicy;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.HttpStatusEntryPoint;
import org.springframework.test.context.junit.jupiter.SpringExtension;
import org.springframework.test.context.web.WebAppConfiguration;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static ak.dev.nibras.app.appupdate.AppUpdateTestSupport.NOW;
import static ak.dev.nibras.app.appupdate.AppUpdateTestSupport.policy;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * AC3: the public policy endpoint (200 / 304 / 404 / 400 / 429, headers, no cookie) and the admin routes (401 without a token, 403 without the role,
 * 400 with the code, audit and cache eviction, the saved policy returned). It runs a small Spring context with the real controllers, the real method
 * security and the same chain rule as {@code SecurityConfig} ({@code /api/v1/admin/**} needs ADMIN); the database and Redis are fakes.
 */
@ExtendWith(SpringExtension.class)
@WebAppConfiguration
@ContextConfiguration(classes = AppUpdateEndpointsTest.Config.class)
class AppUpdateEndpointsTest {

    static final VersionPolicyStore STORE = mock(VersionPolicyStore.class);
    static final MapKv KV = new MapKv();
    static final MutableClock CLOCK = new MutableClock(NOW);

    @Configuration
    @EnableWebMvc
    @EnableWebSecurity
    @EnableMethodSecurity
    static class Config {
        @Bean VersionPolicyCache cache() { return new VersionPolicyCache(STORE, KV, CLOCK); }
        @Bean PolicyRateLimiter limiter() { return new PolicyRateLimiter(KV, CLOCK, 120, "pepper"); }
        @Bean VersionPolicyController publicController(VersionPolicyCache c, PolicyRateLimiter l) { return new VersionPolicyController(c, l, false); }
        @Bean VersionPolicyService service(VersionPolicyCache c) { return new VersionPolicyService(STORE, c); }
        @Bean VersionPolicyAdminController adminController(VersionPolicyService s) { return new VersionPolicyAdminController(s); }
        @Bean(name = "appReleaseAdmins") ReleaseAdmins releaseAdmins() { return new ReleaseAdmins("boss, Release@Nibras.test"); }

        @Bean
        SecurityFilterChain chain(HttpSecurity http) throws Exception {          // the same rules as SecurityConfig, with a plain 401 entry point
            http.csrf(AbstractHttpConfigurer::disable).sessionManagement(sm -> sm.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                    .exceptionHandling(e -> e.authenticationEntryPoint(new HttpStatusEntryPoint(HttpStatus.UNAUTHORIZED)))
                    .authorizeHttpRequests(a -> a.requestMatchers("/api/v1/admin/**").hasRole("ADMIN").anyRequest().permitAll());
            return http.build();
        }
    }

    @Autowired WebApplicationContext ctx;
    MockMvc mvc;

    @BeforeEach
    void setUp() {
        mvc = MockMvcBuilders.webAppContextSetup(ctx).apply(springSecurity()).build();
        reset(STORE);
        KV.data.clear();
        KV.keysTouched.clear();
        KV.down = false;
        KV.clock = CLOCK;
        KV.expiresAt.clear();
    }

    private static final String EXPECTED = "{\"platform\":\"android\",\"latest\":\"2.1.0\",\"recommended\":\"2.1.0\",\"minSupported\":\"1.8.0\",\"blocked\":[\"2.0.3\"],"
            + "\"nextMin\":{\"version\":\"1.9.0\",\"after\":1799755200000},\"minOs\":\"8.0\",\"rolloutPercent\":50,\"requireVersionHeader\":false,"
            + "\"notes\":{\"en\":[\"Faster reels\",\"Better chat on small screens\",\"Fixes for sharing\"]}}";

    private static VersionPolicy example() {
        return new VersionPolicy("android", "2.1.0", "2.1.0", "1.8.0", List.of("2.0.3"), new AppVersions.NextMin("1.9.0", 1_799_755_200_000L), "8.0", 50, false,
                Map.of("en", List.of("Faster reels", "Better chat on small screens", "Fixes for sharing")));
    }

    // ───────── GET /api/v1/app/version-policy ─────────

    @Test
    void publicPolicyIs200WithTheExactFieldsAndTheCacheHeaders() throws Exception {
        when(STORE.find("android")).thenReturn(Optional.of(example()));
        MvcResult r = mvc.perform(get("/api/v1/app/version-policy").param("platform", "android"))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "public, max-age=60, stale-while-revalidate=300"))
                .andExpect(header().exists("ETag"))
                .andExpect(header().doesNotExist("Set-Cookie"))
                .andReturn();
        assertThat(r.getResponse().getContentAsString()).isEqualTo(EXPECTED);
        assertThat(r.getResponse().getContentType()).startsWith(MediaType.APPLICATION_JSON_VALUE);
        assertThat(r.getRequest().getSession(false)).as("no session, no cookie").isNull();
    }

    @Test
    void publicPolicyNeedsNoTokenAndIgnoresOne() throws Exception {
        when(STORE.find("ios")).thenReturn(Optional.of(policy("ios", "2.0.0", "1.0.0")));
        mvc.perform(get("/api/v1/app/version-policy").param("platform", "ios")).andExpect(status().isOk());
        mvc.perform(get("/api/v1/app/version-policy").param("platform", "ios").header("Authorization", "Bearer stale")).andExpect(status().isOk());
    }

    @Test
    void anEtagGives304AndTheSameValidatorSurvivesAFreshRead() throws Exception {
        when(STORE.find("android")).thenReturn(Optional.of(example()));
        String etag = mvc.perform(get("/api/v1/app/version-policy").param("platform", "android")).andReturn().getResponse().getHeader("ETag");
        assertThat(etag).matches("\"[0-9a-f]{32}\"");
        for (String inm : new String[]{etag, "W/" + etag, "\"other\", " + etag, "*"}) {
            MvcResult r = mvc.perform(get("/api/v1/app/version-policy").param("platform", "android").header("If-None-Match", inm)).andExpect(status().isNotModified())
                    .andExpect(header().string("ETag", etag)).andExpect(header().string("Cache-Control", "public, max-age=60, stale-while-revalidate=300")).andReturn();
            assertThat(r.getResponse().getContentAsString()).isEmpty();
        }
        mvc.perform(get("/api/v1/app/version-policy").param("platform", "android").header("If-None-Match", "\"stale\"")).andExpect(status().isOk());
        KV.data.clear();                                                 // another instance, or Redis expired: the validator is of the content, so it is the same
        mvc.perform(get("/api/v1/app/version-policy").param("platform", "android").header("If-None-Match", etag)).andExpect(status().isNotModified());
    }

    @Test
    void aChangedPolicyHasANewEtag() throws Exception {
        when(STORE.find("android")).thenReturn(Optional.of(example()));
        String a = mvc.perform(get("/api/v1/app/version-policy").param("platform", "android")).andReturn().getResponse().getHeader("ETag");
        VersionPolicy changed = new VersionPolicy("android", "2.2.0", null, "1.8.0", List.of(), null, null, 10, false, Map.of());
        when(STORE.find("android")).thenReturn(Optional.of(changed));
        KV.data.clear();
        MvcResult r = mvc.perform(get("/api/v1/app/version-policy").param("platform", "android").header("If-None-Match", a)).andExpect(status().isOk()).andReturn();
        assertThat(r.getResponse().getHeader("ETag")).isNotEqualTo(a);
    }

    @Test
    void noRowIs404() throws Exception {
        when(STORE.find(anyString())).thenReturn(Optional.empty());
        mvc.perform(get("/api/v1/app/version-policy").param("platform", "ios")).andExpect(status().isNotFound())
                .andExpect(header().doesNotExist("Set-Cookie"));
    }

    @Test
    void anyOtherPlatformIs400AndNeverReadsTheDatabase() throws Exception {
        for (String p : new String[]{"web", "windows", "IOS", "android ", "", "ios,android", "../x"}) {
            mvc.perform(get("/api/v1/app/version-policy").param("platform", p)).andExpect(status().isBadRequest()).andExpect(header().string("Cache-Control", "no-store"));
        }
        mvc.perform(get("/api/v1/app/version-policy")).andExpect(status().isBadRequest());
        verify(STORE, never()).find(anyString());
    }

    @Test
    void theRequest121InAMinuteIs429WithRetryAfter() throws Exception {
        when(STORE.find("ios")).thenReturn(Optional.of(policy("ios", "2.0.0", "1.0.0")));
        CLOCK.advance(60_000);                                           // a fresh minute for this test's counters
        for (int i = 0; i < 120; i++) mvc.perform(get("/api/v1/app/version-policy").param("platform", "ios")).andExpect(status().isOk());
        MvcResult r = mvc.perform(get("/api/v1/app/version-policy").param("platform", "ios")).andExpect(status().isTooManyRequests()).andReturn();
        assertThat(Long.parseLong(r.getResponse().getHeader("Retry-After"))).isBetween(1L, 60L);
        CLOCK.advance(60_000);
        mvc.perform(get("/api/v1/app/version-policy").param("platform", "ios")).andExpect(status().isOk());
    }

    // ───────── the admin routes ─────────

    private static final String VALID = "{\"platform\":\"android\",\"latest\":\"2.1.0\",\"minSupported\":\"1.8.0\",\"rolloutPercent\":10,"
            + "\"notes\":{\"en\":[\"  <b>Hi</b>\\u0000  \",\"\"]}}";

    @Test
    void adminRoutesNeedAToken() throws Exception {
        mvc.perform(put("/api/v1/admin/app/version-policy/android").contentType(MediaType.APPLICATION_JSON).content(VALID)).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/v1/admin/app/version-policy/android/audit")).andExpect(status().isUnauthorized());
        verify(STORE, never()).save(any(), anyString());
    }

    @Test
    @WithMockUser(username = "someone", roles = "USER")
    void aPlainUserIs403() throws Exception {
        mvc.perform(put("/api/v1/admin/app/version-policy/android").contentType(MediaType.APPLICATION_JSON).content(VALID)).andExpect(status().isForbidden());
        mvc.perform(get("/api/v1/admin/app/version-policy/android/audit")).andExpect(status().isForbidden());
        verify(STORE, never()).save(any(), anyString());
    }

    @Test
    @WithMockUser(username = "another-admin", roles = "ADMIN")
    void anAdminWhoIsNotAReleaseAdminIs403() throws Exception {
        mvc.perform(put("/api/v1/admin/app/version-policy/android").contentType(MediaType.APPLICATION_JSON).content(VALID)).andExpect(status().isForbidden());
        mvc.perform(get("/api/v1/admin/app/version-policy/android/audit")).andExpect(status().isForbidden());
        verify(STORE, never()).save(any(), anyString());
    }

    @Test
    @WithMockUser(username = "boss", roles = "ADMIN")
    void aReleaseAdminSavesAndGetsTheCleanedPolicyBackAndTheCacheIsEvicted() throws Exception {
        when(STORE.find("android")).thenReturn(Optional.of(policy("android", "2.0.0", "1.0.0")));
        mvc.perform(get("/api/v1/app/version-policy").param("platform", "android")).andExpect(status().isOk());
        assertThat(KV.data).containsKey("app:version-policy:android");
        when(STORE.save(any(), anyString())).thenReturn(Optional.empty());
        MvcResult r = mvc.perform(put("/api/v1/admin/app/version-policy/android").contentType(MediaType.APPLICATION_JSON).content(VALID))
                .andExpect(status().isOk()).andReturn();
        assertThat(r.getResponse().getContentAsString()).isEqualTo(
                "{\"platform\":\"android\",\"latest\":\"2.1.0\",\"recommended\":null,\"minSupported\":\"1.8.0\",\"blocked\":[],\"nextMin\":null,\"minOs\":null,"
                        + "\"rolloutPercent\":10,\"requireVersionHeader\":false,\"notes\":{\"en\":[\"<b>Hi</b>\"]}}");
        assertThat(KV.data).as("the cache key was deleted").doesNotContainKey("app:version-policy:android");
        ArgumentCaptor<VersionPolicy> saved = ArgumentCaptor.forClass(VersionPolicy.class);
        verify(STORE).save(saved.capture(), eq("unknown"));            // the mock user is not a Nibras User; in the app the name of the admin is stored
        assertThat(saved.getValue().notes().get("en")).containsExactly("<b>Hi</b>");
    }

    @Test
    @WithMockUser(username = "release@nibras.test", roles = "ADMIN")
    void theAllowListMatchesCaseInsensitivelyAndByEmailToo() throws Exception {
        mvc.perform(get("/api/v1/admin/app/version-policy/android/audit")).andExpect(status().isOk());
    }

    @Test
    @WithMockUser(username = "boss", roles = "ADMIN")
    void aBadPolicyIs400WithTheCodeAndNothingIsSaved() throws Exception {
        String[][] cases = {
                {"{\"platform\":\"android\",\"latest\":\"2.0.0\",\"minSupported\":\"2.0.1\",\"rolloutPercent\":100}", "min_above_latest"},
                {"{\"platform\":\"android\",\"latest\":\"2.0.0\",\"minSupported\":\"1.0.0\",\"rolloutPercent\":100,\"blocked\":[\"2.0.0\"]}", "blocked_latest"},
                {"{\"platform\":\"ios\",\"latest\":\"2.0.0\",\"minSupported\":\"1.0.0\",\"rolloutPercent\":100}", "platform"},
                {"{\"platform\":\"android\",\"latest\":\"v2\",\"minSupported\":\"1.0.0\",\"rolloutPercent\":100}", "latest"},
                {"{\"platform\":\"android\",\"latest\":\"2.0.0\",\"minSupported\":\"1.0.0\",\"rolloutPercent\":101}", "rollout"},
                {"{\"platform\":\"android\",\"latest\":\"2.0.0\",\"minSupported\":\"1.0.0\",\"rolloutPercent\":1.5}", "rollout"},
                {"{\"platform\":\"android\",\"latest\":\"2.0.0\",\"minSupported\":\"1.0.0\",\"rolloutPercent\":1,\"nextMin\":{\"version\":\"1.5\",\"after\":9007199254740992}}", "next_min"},
                {"[]", "shape"}, {"\"x\"", "shape"},
        };
        for (String[] c : cases) {
            MvcResult r = mvc.perform(put("/api/v1/admin/app/version-policy/android").contentType(MediaType.APPLICATION_JSON).content(c[0])).andExpect(status().isBadRequest()).andReturn();
            assertThat(r.getResponse().getContentAsString()).as(c[0]).contains("\"code\":\"" + c[1] + "\"");
        }
        mvc.perform(put("/api/v1/admin/app/version-policy/web").contentType(MediaType.APPLICATION_JSON).content(VALID)).andExpect(status().isBadRequest());
        mvc.perform(put("/api/v1/admin/app/version-policy/android").contentType(MediaType.APPLICATION_JSON).content("{not json")).andExpect(status().isBadRequest());
        verify(STORE, never()).save(any(), anyString());
    }

    @Test
    @WithMockUser(username = "boss", roles = "ADMIN")
    void aDatabaseConstraintRefusalIs400NotA500() throws Exception {
        when(STORE.save(any(), anyString())).thenThrow(new DataIntegrityViolationException("avp_notes"));
        MvcResult r = mvc.perform(put("/api/v1/admin/app/version-policy/android").contentType(MediaType.APPLICATION_JSON).content(VALID)).andExpect(status().isBadRequest()).andReturn();
        assertThat(r.getResponse().getContentAsString()).contains("\"code\":\"rejected_by_database\"");
    }

    @Test
    @WithMockUser(username = "boss", roles = "ADMIN")
    void theAuditTrailIsReturnedNewestFirstWithBeforeAndAfterAndTheLimitIsClamped() throws Exception {
        String before = "{\"platform\":\"android\",\"latest\":\"2.0.0\",\"minSupported\":\"1.0.0\"}";
        when(STORE.audit(eq("android"), org.mockito.ArgumentMatchers.anyInt())).thenReturn(List.of(
                new VersionPolicyStore.AuditRow(2, "android", java.time.OffsetDateTime.parse("2026-12-29T12:00:00Z"), "boss", before, "{\"latest\":\"2.1.0\"}"),
                new VersionPolicyStore.AuditRow(1, "android", java.time.OffsetDateTime.parse("2026-12-28T12:00:00Z"), "boss", null, "{\"latest\":\"2.0.0\"}")));
        MvcResult r = mvc.perform(get("/api/v1/admin/app/version-policy/android/audit")).andExpect(status().isOk()).andReturn();
        assertThat(r.getResponse().getContentAsString()).isEqualTo(
                "[{\"id\":2,\"platform\":\"android\",\"changedAt\":\"2026-12-29T12:00:00Z\",\"changedBy\":\"boss\",\"before\":" + before + ",\"after\":{\"latest\":\"2.1.0\"}},"
                        + "{\"id\":1,\"platform\":\"android\",\"changedAt\":\"2026-12-28T12:00:00Z\",\"changedBy\":\"boss\",\"before\":null,\"after\":{\"latest\":\"2.0.0\"}}]");
        verify(STORE).audit("android", 50);
        mvc.perform(get("/api/v1/admin/app/version-policy/android/audit").param("limit", "9999")).andExpect(status().isOk());
        verify(STORE).audit("android", 200);
        mvc.perform(get("/api/v1/admin/app/version-policy/android/audit").param("limit", "0")).andExpect(status().isOk());
        mvc.perform(get("/api/v1/admin/app/version-policy/web/audit")).andExpect(status().isBadRequest());
    }

    // ───────── who may use the admin routes ─────────

    @Test
    void withoutAnAllowListEveryAdminMayAndAnonymousNeverMay() {
        ReleaseAdmins open = new ReleaseAdmins("");
        org.springframework.security.core.Authentication admin = new org.springframework.security.authentication.TestingAuthenticationToken("x", "p", "ROLE_ADMIN");
        assertThat(open.restricted()).isFalse();
        assertThat(open.allowed(admin)).isTrue();
        assertThat(open.allowed(null)).isFalse();
        assertThat(new ReleaseAdmins(" , ,").restricted()).as("blanks do not make a list").isFalse();
        assertThat(new ReleaseAdmins("a").allowed(admin)).isFalse();
    }
}
