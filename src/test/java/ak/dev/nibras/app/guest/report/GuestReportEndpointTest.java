package ak.dev.nibras.app.guest.report;

import ak.dev.nibras.app.guest.api.GuestExceptionAdvice;
import ak.dev.nibras.app.guest.config.GuestProperties;
import ak.dev.nibras.app.guest.rules.GuestRules;
import ak.dev.nibras.app.guest.web.GuestBudgetStore;
import ak.dev.nibras.app.guest.web.GuestFeatureGuard;
import ak.dev.nibras.app.guest.web.GuestPublicFilter;
import ak.dev.nibras.app.guest.web.GuestRateLimiter;
import ak.dev.nibras.app.guest.web.MemoryGuestBudgetStore;
import ak.dev.nibras.app.settings.safety.entity.Report;
import ak.dev.nibras.app.settings.safety.enums.ReportReason;
import ak.dev.nibras.app.settings.safety.enums.ReportState;
import ak.dev.nibras.app.settings.safety.enums.ReportTargetType;
import ak.dev.nibras.app.settings.safety.enums.Resolution;
import ak.dev.nibras.app.settings.safety.repository.ReportRepository;
import ak.dev.nibras.app.settings.safety.service.ReportEvidenceService;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

/** The public report form (decision D7): filter + controller + service, with the guest views and the report table mocked. */
class GuestReportEndpointTest {

    static final String PATH = "/api/v1/public/reports";
    static final String OK = "{\"received\":true}";

    ReportRepository repo = mock(ReportRepository.class);
    ReportEvidenceService evidence = mock(ReportEvidenceService.class);
    GuestReportTargets targets = mock(GuestReportTargets.class);
    GuestProperties props = new GuestProperties(true, 100, "pep", "", "", "", "", 3, "", "", "", "", "http://localhost");
    GuestRateLimiter limiter = new GuestRateLimiter(new MemoryGuestBudgetStore(), "pep");
    MockMvc mvc;

    @BeforeEach
    void setUp() {
        when(repo.save(any(Report.class))).thenAnswer(i -> i.getArgument(0));
        mvc = build(limiter);
    }

    MockMvc build(GuestRateLimiter l) {
        GuestReportController c = new GuestReportController(l, targets, new PublicReportService(repo, evidence), false);
        return MockMvcBuilders.standaloneSetup(c).setControllerAdvice(new GuestExceptionAdvice())
                .addFilters(new GuestPublicFilter(new GuestFeatureGuard(props), l, props, false)).build();
    }

    static String gid() {
        byte[] b = new byte[16];
        new java.security.SecureRandom().nextBytes(b);
        return java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(b);
    }

    MvcResult send(String ip, String guestId, String body) throws Exception {
        MockHttpServletRequestBuilder b = post(PATH).servletPath(PATH).contentType(MediaType.APPLICATION_JSON).content(body)
                .with(r -> { r.setRemoteAddr(ip); return r; });
        if (guestId != null) b.header("X-Guest-Id", guestId);
        return mvc.perform(b).andReturn();
    }

    static String body(String kind, String id, String reason) {
        return "{\"targetKind\":\"" + kind + "\",\"targetId\":\"" + id + "\",\"reason\":\"" + reason + "\"}";
    }

    void visible(ReportTargetType t, UUID id) {
        when(targets.resolve(any(), any())).thenReturn(Optional.of(new GuestReportTargets.Target(t, id)));
    }

    // ───────────── accepted ─────────────

    @Test
    void validReportIs202AndStoredAsAnAnonymousRowWithTheExpectedShape() throws Exception {
        UUID post = UUID.randomUUID();
        visible(ReportTargetType.POST, post);
        String json = "{\"targetKind\":\"post\",\"targetId\":\"" + post + "\",\"reason\":\"spam\",\"details\":\"line one\\u0007\\nline two\\u202E\","
                + "\"contactEmail\":\"  Someone@Example.COM \",\"website\":\"\"}";
        MvcResult r = send("198.51.100.1", gid(), json);
        assertThat(r.getResponse().getStatus()).isEqualTo(202);
        assertThat(r.getResponse().getContentAsString()).isEqualTo(OK);
        assertThat(r.getResponse().getHeader("Cache-Control")).isEqualTo("no-store");
        assertThat(r.getResponse().getHeader("Set-Cookie")).isNull();
        assertThat(r.getResponse().getHeaderNames()).noneMatch(h -> h.equalsIgnoreCase("Set-Cookie"));

        ArgumentCaptor<Report> cap = ArgumentCaptor.forClass(Report.class);
        verify(repo).save(cap.capture());
        Report s = cap.getValue();
        assertThat(s.getReporterId()).isNull();
        assertThat(s.getSource()).isEqualTo("PUBLIC_FORM");
        assertThat(s.getTargetType()).isEqualTo(ReportTargetType.POST);
        assertThat(s.getTargetId()).isEqualTo(post);
        assertThat(s.getReason()).isEqualTo(ReportReason.SPAM);
        assertThat(s.getDetails()).isEqualTo("line one \nline two");          // control and bidi characters become spaces, line breaks stay
        assertThat(s.getContactEmail()).isEqualTo("Someone@Example.COM");
        assertThat(s.getState()).isEqualTo(ReportState.SUBMITTED);
        assertThat(s.getResolution()).isEqualTo(Resolution.NONE);
        assertThat(s.getGroupKey()).isEqualTo(post + ":SPAM");
        verify(evidence).snapshotIfAbsent(s);
    }

    @Test
    void aMalformedEmailIsDroppedButTheReportIsKept() throws Exception {
        UUID u = UUID.randomUUID();
        visible(ReportTargetType.USER, u);
        send("198.51.100.2", null, "{\"targetKind\":\"profile\",\"targetId\":\"someone\",\"reason\":\"HARASSMENT\",\"contactEmail\":\"not an email\"}");
        ArgumentCaptor<Report> cap = ArgumentCaptor.forClass(Report.class);
        verify(repo).save(cap.capture());
        assertThat(cap.getValue().getContactEmail()).isNull();
        assertThat(cap.getValue().getTargetType()).isEqualTo(ReportTargetType.USER);
        assertThat(PublicReportRequest.cleanEmail("a@b")).isNull();
        assertThat(PublicReportRequest.cleanEmail("a@b.co")).isEqualTo("a@b.co");
        assertThat(PublicReportRequest.cleanEmail("a@b.co\n")).isEqualTo("a@b.co");
        assertThat(PublicReportRequest.cleanEmail("<a@b.co>")).isNull();
    }

    // ───────────── dropped silently: 202, nothing stored ─────────────

    @Test
    void honeypotAnswers202StoresNothingAndDoesNotEvenLookTheTargetUp() throws Exception {
        for (String hp : new String[]{"\"http://spam.example\"", "true", "1", "[\"x\"]"}) {
            MvcResult r = send("198.51.100.3", gid(), "{\"targetKind\":\"post\",\"targetId\":\"x\",\"reason\":\"SPAM\",\"website\":" + hp + "}");
            assertThat(r.getResponse().getStatus()).as(hp).isEqualTo(202);
            assertThat(r.getResponse().getContentAsString()).isEqualTo(OK);
        }
        // a honeypot wins even over an otherwise invalid body
        assertThat(send("198.51.100.3", null, "{\"reason\":\"NOPE\",\"website\":\"x\"}").getResponse().getStatus()).isEqualTo(202);
        verify(repo, never()).save(any());
        verify(targets, never()).resolve(any(), any());
    }

    @Test
    void hiddenOrMissingTargetLooksExactlyLikeASuccess() throws Exception {
        UUID real = UUID.randomUUID();
        visible(ReportTargetType.POST, real);
        MvcResult ok = send("198.51.100.4", null, body("post", real.toString(), "SPAM"));
        when(targets.resolve(any(), any())).thenReturn(Optional.empty());
        MvcResult hidden = send("198.51.100.5", null, body("post", UUID.randomUUID().toString(), "SPAM"));
        assertThat(hidden.getResponse().getStatus()).isEqualTo(ok.getResponse().getStatus()).isEqualTo(202);
        assertThat(hidden.getResponse().getContentAsString()).isEqualTo(ok.getResponse().getContentAsString());
        for (String h : new String[]{"Cache-Control", "Content-Type", "X-Robots-Tag"}) assertThat(hidden.getResponse().getHeader(h)).as(h).isEqualTo(ok.getResponse().getHeader(h));
        verify(repo).save(any(Report.class));                       // only the visible one
    }

    // ───────────── 400 ─────────────

    @Test
    void badInputIs400WithAConstantBody() throws Exception {
        String valid = body("post", UUID.randomUUID().toString(), "SPAM");
        String[] bad = {
                "not json", "[]", "\"x\"", "{}", "",
                body("video", "x", "SPAM"),                                             // unknown targetKind
                body("post", "x", "NOT_A_REASON"),                                      // unknown reason
                "{\"targetKind\":\"post\",\"targetId\":\"x\"}",                         // reason missing
                "{\"targetKind\":\"post\",\"reason\":\"SPAM\"}",                        // target missing
                "{\"targetKind\":5,\"targetId\":\"x\",\"reason\":\"SPAM\"}",            // wrong type
                body("post", "x".repeat(65), "SPAM"),                                   // id too long
                valid.replace("}", ",\"details\":\"" + "d".repeat(1001) + "\"}"),       // details too long
                valid.replace("}", ",\"details\":7}"),                                  // details not a string
                valid.replace("}", ",\"contactEmail\":\"" + "e".repeat(250) + "@x.co\"}"),   // e-mail too long
                valid.replace("}", ",\"details\":\"" + "d".repeat(9000) + "\"}"),       // body over 8 KB
        };
        int n = 0;
        for (String b : bad) {
            MvcResult r = send("10.9.0." + (++n), null, b);                          // one address each: the hourly limit is not what is tested here
            assertThat(r.getResponse().getStatus()).as(b.length() > 80 ? b.substring(0, 40) : b).isEqualTo(400);
            assertThat(r.getResponse().getContentAsString()).isEqualTo("{\"status\":400,\"error\":\"bad_request\"}");
            assertThat(r.getResponse().getHeader("Cache-Control")).isEqualTo("no-store");
        }
        // exactly 1000 characters of details and every reason of the signed-in form are fine
        visible(ReportTargetType.POST, UUID.randomUUID());
        assertThat(send("198.51.100.7", null, valid.replace("}", ",\"details\":\"" + "d".repeat(1000) + "\"}")).getResponse().getStatus()).isEqualTo(202);
        verify(repo).save(any(Report.class));
        for (ReportReason rr : ReportReason.values()) assertThat(PublicReportRequest.parse(body("post", "x", rr.name()).getBytes()).reason).isEqualTo(rr);
    }

    @Test
    void onlyPostIsAllowedOnTheReportPathAndNothingElseOnThePrefixWrites() throws Exception {
        assertThat(mvc.perform(get(PATH).servletPath(PATH)).andReturn().getResponse().getStatus()).isEqualTo(404);
        assertThat(mvc.perform(put(PATH).servletPath(PATH)).andReturn().getResponse().getStatus()).isEqualTo(405);
        assertThat(mvc.perform(post("/api/v1/public/reels").servletPath("/api/v1/public/reels")).andReturn().getResponse().getStatus()).isEqualTo(405);
    }

    // ───────────── limits ─────────────

    @Test
    void theNumbersOfTheLimitsArePinned() {
        assertThat(GuestRules.GUEST_BUDGETS.get(GuestRules.BudgetKind.REPORT)).isEqualTo(new GuestRules.Budget(5, 3, 5, 3_600_000));
        assertThat(GuestRules.GUEST_BUDGETS.get(GuestRules.BudgetKind.REPORT_TARGET)).isEqualTo(new GuestRules.Budget(2, 2, 2, 3_600_000));
        assertThat(GuestRules.GUEST_BUDGETS.get(GuestRules.BudgetKind.RENDER)).isEqualTo(new GuestRules.Budget(600, 600, 600, 60_000));
        assertThat(GuestRules.BudgetKind.REPORT.wire).isEqualTo("report");
    }

    @Test
    void sixthReportFromOneAddressIs429WithRetryAfter() throws Exception {
        visible(ReportTargetType.POST, UUID.randomUUID());
        for (int i = 1; i <= 5; i++) assertThat(send("203.0.113.9", null, body("post", UUID.randomUUID().toString(), "SPAM")).getResponse().getStatus()).as("request %d", i).isEqualTo(202);
        MvcResult r = send("203.0.113.9", null, body("post", UUID.randomUUID().toString(), "SPAM"));
        assertThat(r.getResponse().getStatus()).isEqualTo(429);
        assertThat(Long.parseLong(r.getResponse().getHeader("Retry-After"))).isBetween(1L, 3600L);
        assertThat(r.getResponse().getHeader("Cache-Control")).isEqualTo("no-store");
        assertThat(r.getResponse().getContentAsString()).isEqualTo("{\"status\":429,\"error\":\"rate_limited\"}");
        assertThat(send("203.0.113.10", null, body("post", UUID.randomUUID().toString(), "SPAM")).getResponse().getStatus()).as("another address").isEqualTo(202);
    }

    @Test
    void fourthReportOfOneGuestIdIs429EvenFromChangingAddresses() throws Exception {
        visible(ReportTargetType.POST, UUID.randomUUID());
        String g = gid();
        for (int i = 1; i <= 3; i++) assertThat(send("192.0.2." + i, g, body("post", UUID.randomUUID().toString(), "SPAM")).getResponse().getStatus()).isEqualTo(202);
        assertThat(send("192.0.2.40", g, body("post", UUID.randomUUID().toString(), "SPAM")).getResponse().getStatus()).isEqualTo(429);
        assertThat(send("192.0.2.41", gid(), body("post", UUID.randomUUID().toString(), "SPAM")).getResponse().getStatus()).as("another id").isEqualTo(202);
    }

    @Test
    void thirdReportOfTheSameTargetFromOneAddressIs429AndAHiddenTargetBehavesTheSame() throws Exception {
        for (boolean exists : new boolean[]{true, false}) {
            if (exists) visible(ReportTargetType.POST, UUID.randomUUID()); else when(targets.resolve(any(), any())).thenReturn(Optional.empty());
            String id = UUID.randomUUID().toString(), ip = exists ? "198.18.0.1" : "198.18.0.2";
            assertThat(send(ip, null, body("post", id, "SPAM")).getResponse().getStatus()).isEqualTo(202);
            assertThat(send(ip, null, body("post", id.toUpperCase(), "HATE_SPEECH")).getResponse().getStatus()).isEqualTo(202);
            assertThat(send(ip, null, body("post", id, "OTHER")).getResponse().getStatus()).as("3rd on the same target, exists=%s", exists).isEqualTo(429);
            assertThat(send(ip, null, body("post", UUID.randomUUID().toString(), "SPAM")).getResponse().getStatus()).as("another target").isEqualTo(202);
        }
    }

    @Test
    void whenRedisIsDownTheInMemoryFallbackStillLimits() throws Exception {
        GuestBudgetStore broken = (kind, ip, dev, now) -> { throw new IllegalStateException("redis down"); };
        mvc = build(new GuestRateLimiter(broken, "pep"));
        visible(ReportTargetType.POST, UUID.randomUUID());
        for (int i = 1; i <= 5; i++) assertThat(send("198.19.0.1", gid(), body("post", UUID.randomUUID().toString(), "SPAM")).getResponse().getStatus()).as("request %d", i).isEqualTo(202);
        assertThat(send("198.19.0.1", gid(), body("post", UUID.randomUUID().toString(), "SPAM")).getResponse().getStatus()).isEqualTo(429);
    }

    @Test
    void theFormStillWorksWhenGuestBrowsingIsSwitchedOff() throws Exception {
        props.setEnabled(false);
        visible(ReportTargetType.POST, UUID.randomUUID());
        assertThat(send("198.51.100.77", null, body("post", UUID.randomUUID().toString(), "SPAM")).getResponse().getStatus()).isEqualTo(202);
        props.setEnabled(true);
    }

    // ───────────── no personal data in any log ─────────────

    ListAppender<ILoggingEvent> logs;
    Logger root;

    @BeforeEach
    void captureLogs() {
        root = (Logger) LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME);
        logs = new ListAppender<>();
        logs.start();
        root.addAppender(logs);
    }

    @AfterEach
    void releaseLogs() {
        root.detachAppender(logs);
    }

    @Test
    void nothingTheSenderTypedAndNoAddressOrIdIsEverLogged() throws Exception {
        String g = gid(), ip = "203.0.113.200", secretText = "ZQX-secret-details-ZQX", mail = "zqx.private@example.org", tid = UUID.randomUUID().toString();
        visible(ReportTargetType.POST, UUID.fromString(tid));
        send(ip, g, "{\"targetKind\":\"post\",\"targetId\":\"" + tid + "\",\"reason\":\"SPAM\",\"details\":\"" + secretText + "\",\"contactEmail\":\"" + mail + "\"}");
        send(ip, g, "{\"targetKind\":\"post\",\"targetId\":\"" + tid + "\",\"reason\":\"SPAM\",\"details\":\"" + secretText + "\",\"website\":\"" + secretText + "\"}");
        send(ip, g, "{\"targetKind\":\"post\",\"targetId\":\"" + tid + "\",\"reason\":\"" + secretText + "\"}");        // 400
        send(ip, g, "{ broken " + secretText);                                                                           // 400
        when(targets.resolve(any(), any())).thenThrow(new IllegalStateException(secretText + mail));                      // 503 path
        send(ip, g, body("post", tid.replace('a', 'b'), "SPAM"));
        for (int i = 0; i < 8; i++) send(ip, g, body("post", UUID.randomUUID().toString(), "SPAM"));                     // reach 429
        assertThat(logs.list).isNotNull();
        for (ILoggingEvent e : logs.list) {
            String all = e.getFormattedMessage() + " " + (e.getThrowableProxy() == null ? "" : e.getThrowableProxy().getMessage()) + " " + e.getMDCPropertyMap();
            for (String forbidden : new String[]{secretText, mail, ip, g, tid}) assertThat(all).as("log line of %s", e.getLoggerName()).doesNotContain(forbidden);
        }
    }
}
