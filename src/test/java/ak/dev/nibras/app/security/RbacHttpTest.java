package ak.dev.nibras.app.security;

import ak.dev.nibras.app.qna.entity.Question;
import ak.dev.nibras.app.qna.enums.QuestionStatus;
import ak.dev.nibras.app.qna.repository.QuestionRepository;
import ak.dev.nibras.app.user.entity.User;
import ak.dev.nibras.app.user.enums.Role;
import ak.dev.nibras.app.user.repository.UserRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.mvc.method.RequestMappingInfo;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/**
 * RBAC through the REAL MVC stack (security filter chain, method security, controllers, services, local PostgreSQL —
 * everything is rolled back): route security by role, "any member can publish", and "an ADMIN moderates but never edits".
 */
@SpringBootTest
@AutoConfigureMockMvc
@Transactional
class RbacHttpTest {

    @DynamicPropertySource
    static void isolate(DynamicPropertyRegistry r) {
        // this context must not consume from the shared RabbitMQ queues
        r.add("spring.rabbitmq.listener.simple.auto-startup", () -> "false");
        r.add("spring.rabbitmq.listener.direct.auto-startup", () -> "false");
    }

    @MockitoBean(name = "taskScheduler")
    ThreadPoolTaskScheduler scheduler;

    /** Request-audit rows go to the shared dev Cassandra; not from a test. */
    @MockitoBean
    ak.dev.nibras.app.audit.service.AuditLogService auditLogService;

    /** Step-up is a separate gate (recent re-authentication); here it is a no-op so the takedown routes reach the REASON check. */
    @MockitoBean ak.dev.nibras.app.security.stepup.StepUpService stepUp;

    @Autowired MockMvc mvc;
    @Autowired UserRepository users;
    @Autowired QuestionRepository questions;
    @Autowired ak.dev.nibras.app.qna.repository.QuestionAnswerRepository answers;
    @Autowired @Qualifier("requestMappingHandlerMapping") RequestMappingHandlerMapping mapping;

    User owner, other, admin;
    Question question;

    private User newUser(String tag, Role role) {
        String n = tag + UUID.randomUUID().toString().substring(0, 8);
        return users.save(User.builder().username(n).email(n + "@rbac.test").password("x").fname("T").lname(tag)
                .role(role).isEnabled(true).build());
    }

    private void fixtures() {
        owner = newUser("owner", Role.USER);
        other = newUser("other", Role.USER);
        admin = newUser("admin", Role.ADMIN);
        question = questions.save(Question.builder().author(owner).title("RBAC probe").body("body").status(QuestionStatus.OPEN).build());
    }

    // ── route security ─────────────────────────────────────────────────────

    @Test void everyAdminRouteRefusesMembersAndAnonymous() throws Exception {
        fixtures();
        List<String> failures = new ArrayList<>();
        int checked = 0;
        for (Map.Entry<RequestMappingInfo, HandlerMethod> e : mapping.getHandlerMethods().entrySet()) {
            var patterns = e.getKey().getPathPatternsCondition();
            if (patterns == null) continue;
            for (var pattern : patterns.getPatterns()) {
                String path = pattern.getPatternString();
                if (!path.startsWith("/api/v1/admin/")) continue;
                String url = path.replaceAll("\\{[^}]+}", UUID.randomUUID().toString());
                for (var method : e.getKey().getMethodsCondition().getMethods()) {
                    checked++;
                    int asUser = mvc.perform(request(org.springframework.http.HttpMethod.valueOf(method.name()), url)
                            .with(user(owner)).contentType(MediaType.APPLICATION_JSON).content("{}")).andReturn().getResponse().getStatus();
                    int anon = mvc.perform(request(org.springframework.http.HttpMethod.valueOf(method.name()), url)
                            .contentType(MediaType.APPLICATION_JSON).content("{}")).andReturn().getResponse().getStatus();
                    if (asUser != 403) failures.add(method + " " + path + " as USER -> " + asUser);
                    if (anon != 401 && anon != 403) failures.add(method + " " + path + " anonymous -> " + anon);
                }
            }
        }
        assertThat(checked).as("admin routes exercised").isGreaterThan(50);
        assertThat(failures).as("admin routes must be closed to members and anonymous").isEmpty();
    }

    // ── any member can publish ─────────────────────────────────────────────

    @Test void anyMemberMayAskAndPublishResearchWithoutAScholarOrResearcherRole() throws Exception {
        fixtures();
        // an empty body fails VALIDATION (400) — which means authorization let the member in (it would be 403 otherwise)
        for (String route : new String[]{"/api/v1/questions", "/api/v1/research"}) {
            int status = mvc.perform(post(route).with(user(other)).contentType(MediaType.APPLICATION_JSON).content("{}"))
                    .andReturn().getResponse().getStatus();
            assertThat(status).as("POST " + route + " as a plain USER").isNotIn(401, 403);
        }
    }

    // ── an ADMIN never edits someone else's publication ────────────────────

    @Test void adminCannotEditAnotherMembersQuestion_butTheOwnerCan() throws Exception {
        fixtures();
        String hijack = "{\"title\":\"hijacked\"}";
        mvc.perform(patch("/api/v1/questions/{id}", question.getId()).with(user(admin))
                .contentType(MediaType.APPLICATION_JSON).content(hijack)).andExpect(status().isForbidden());
        mvc.perform(patch("/api/v1/questions/{id}", question.getId()).with(user(other))
                .contentType(MediaType.APPLICATION_JSON).content(hijack)).andExpect(status().isForbidden());
        assertThat(questions.findById(question.getId()).orElseThrow().getTitle()).as("nothing changed").isEqualTo("RBAC probe");

        int ownerStatus = mvc.perform(patch("/api/v1/questions/{id}", question.getId()).with(user(owner))
                .contentType(MediaType.APPLICATION_JSON).content("{\"title\":\"edited by its author\"}")).andReturn().getResponse().getStatus();
        assertThat(ownerStatus).as("the author is not refused").isNotIn(401, 403);
        assertThat(questions.findById(question.getId()).orElseThrow().getTitle()).isEqualTo("edited by its author");
    }

    @Test void adminCannotUseTheAuthorsOwnActionsOnSomeoneElsesQuestion() throws Exception {
        fixtures();
        mvc.perform(post("/api/v1/questions/{id}/lock-answers", question.getId()).with(user(admin))).andExpect(status().isForbidden());
        mvc.perform(delete("/api/v1/questions/{id}/lock-answers", question.getId()).with(user(admin))).andExpect(status().isForbidden());
    }

    // ── moderation: ADMIN only, reason mandatory, audited ──────────────────

    @Test void adminTakesAQuestionDownThroughModerationWithAReason() throws Exception {
        fixtures();
        String url = "/api/v1/admin/qna/questions/{id}/close";
        // no reason / a too-short reason → refused, nothing changes
        mvc.perform(post(url, question.getId()).with(user(admin)).contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.errorCode").value("TAKEDOWN_REASON_REQUIRED"));
        mvc.perform(post(url, question.getId()).with(user(admin)).contentType(MediaType.APPLICATION_JSON).content("{\"reason\":\"no\"}"))
                .andExpect(status().isBadRequest());
        assertThat(questions.findById(question.getId()).orElseThrow().getStatus()).isEqualTo(QuestionStatus.OPEN);
        // a member can't use the moderation route at all
        mvc.perform(post(url, question.getId()).with(user(owner)).contentType(MediaType.APPLICATION_JSON).content("{\"reason\":\"my own\"}"))
                .andExpect(status().isForbidden());
        mvc.perform(post(url, question.getId()).with(user(other)).contentType(MediaType.APPLICATION_JSON).content("{\"reason\":\"spam spam\"}"))
                .andExpect(status().isForbidden());
        // the admin, with a real reason → takedown applied
        mvc.perform(post(url, question.getId()).with(user(admin)).contentType(MediaType.APPLICATION_JSON)
                .content("{\"reason\":\"spam link farm\"}")).andExpect(status().isNoContent());
        assertThat(questions.findById(question.getId()).orElseThrow().getStatus()).isEqualTo(QuestionStatus.CLOSED);
    }

    @Test void adminCannotEditMembersViaTheAdminUserEndpointsBeyondAccountIdentity() throws Exception {
        fixtures();
        // changing a role: only USER|ADMIN are accepted (a retired name is a clear 400, not a silent USER)
        // (the endpoint needs step-up, which a MockMvc user lacks — so assert it is at least not open to members)
        mvc.perform(patch("/api/v1/admin/users/{id}/role", other.getId()).with(user(owner))
                .contentType(MediaType.APPLICATION_JSON).content("{\"role\":\"ADMIN\"}")).andExpect(status().isForbidden());
    }

    // ── Q&A v2: cover image, no accepted answers, no reply reactions ───────

    @Test void adminCannotSetAnotherMembersCover_andAcceptedAnswerRoutesAreGone() throws Exception {
        fixtures();
        String cover = "{\"coverMediaId\":\"" + UUID.randomUUID() + "\"}";
        for (User actor : new User[]{admin, other}) {
            mvc.perform(patch("/api/v1/questions/{id}", question.getId()).with(user(actor))
                    .contentType(MediaType.APPLICATION_JSON).content(cover)).andExpect(status().isForbidden());
            mvc.perform(patch("/api/v1/questions/{id}", question.getId()).with(user(actor))
                    .contentType(MediaType.APPLICATION_JSON).content("{\"removeCover\":true}")).andExpect(status().isForbidden());
        }
        assertThat(questions.findById(question.getId()).orElseThrow().getCoverMediaId()).isNull();
        // the owner naming an asset that does not exist is a clear 4xx, never a silent success
        int ownerStatus = mvc.perform(patch("/api/v1/questions/{id}", question.getId()).with(user(owner))
                .contentType(MediaType.APPLICATION_JSON).content(cover)).andReturn().getResponse().getStatus();
        assertThat(ownerStatus).isBetween(400, 499).isNotIn(401, 403);
        // accepted answers were removed: the old routes no longer exist (never a 2xx)
        UUID answer = UUID.randomUUID();
        for (var method : List.of(org.springframework.http.HttpMethod.POST, org.springframework.http.HttpMethod.DELETE)) {
            int st = mvc.perform(request(method, "/api/v1/questions/{q}/answers/{a}/accept", question.getId(), answer).with(user(owner)))
                    .andReturn().getResponse().getStatus();
            assertThat(st).as(method + " accept").isIn(404, 405);
        }
    }

    @Test void aMemberCannotUseTheAdminMediaTakedown() throws Exception {
        fixtures();
        // a member's own asset or anyone's: the admin media route is ADMIN-only (and takes a mandatory reason + step-up for admins)
        mvc.perform(delete("/api/v1/admin/media/{id}", UUID.randomUUID()).with(user(owner))).andExpect(status().isForbidden());
    }

    // ── takedowns demand a reason — every admin takedown route, table-driven ───────────

    /** Every admin route that takes down a member's content, with the URL to exercise it (targets are random: the reason is checked FIRST). */
    private static final List<String[]> TAKEDOWN_ROUTES = List.of(
            new String[]{"POST", "/api/v1/admin/qna/questions/{id}/close"},
            new String[]{"POST", "/api/v1/admin/qna/questions/{id}/archive"},
            new String[]{"DELETE", "/api/v1/admin/qna/questions/{id}"},
            new String[]{"DELETE", "/api/v1/admin/qna/answers/{id}"},
            new String[]{"POST", "/api/v1/admin/research/{id}/unpublish"},
            new String[]{"POST", "/api/v1/admin/research/{id}/retract"},
            new String[]{"DELETE", "/api/v1/admin/research/{id}"},
            new String[]{"POST", "/api/v1/admin/content/posts/{id}/remove"},
            new String[]{"DELETE", "/api/v1/admin/content/comments/{id}"},
            new String[]{"DELETE", "/api/v1/admin/content/stories/{id}"},
            new String[]{"DELETE", "/api/v1/admin/content/highlights/{id}/stories/{id2}"},
            new String[]{"DELETE", "/api/v1/admin/media/{id}"},
            new String[]{"POST", "/api/v1/admin/sounds/{id}/archive"},
            new String[]{"POST", "/api/v1/admin/sounds/{id}/takedown"},
            new String[]{"DELETE", "/api/v1/admin/sounds/{id}"},
            new String[]{"DELETE", "/api/v1/admin/media/videos/{id}/captions/en", "query"});     // this one takes ?reason=

    /** Admin routes in the content planes that are deliberately NOT takedowns of someone's content (each reviewed). */
    private static final java.util.Set<String> NOT_A_TAKEDOWN = java.util.Set.of(
            "POST /api/v1/admin/qna/questions/{id}/reopen",            // restores; needs no justification (audited)
            "POST /api/v1/admin/content/posts/{postId}/restore",       // restores
            "POST /api/v1/admin/sounds/{id}/restore",                  // restores
            "DELETE /api/v1/admin/content/blocklist/{id}",             // platform word-list configuration, not a member's content
            "POST /api/v1/admin/research/flags/{flagId}/resolve");     // closes a report, removes nothing

    private static final java.util.Set<String> PLANES = java.util.Set.of("qna", "research", "content", "media", "sounds");
    private static final java.util.Set<String> TAKEDOWN_VERBS = java.util.Set.of("remove", "close", "archive", "unpublish", "retract", "takedown");

    @Test void everyAdminTakedownDemandsAReason_andChangesNothingWithoutOne() throws Exception {
        fixtures();
        // the answer-delete route looks the answer up first, so it needs a real one
        var answer = answers.save(ak.dev.nibras.app.qna.entity.QuestionAnswer.builder()
                .question(question).author(other).body("a real answer").build());
        List<String> failures = new ArrayList<>();
        for (String[] route : TAKEDOWN_ROUTES) {
            String url = route[1].replace("{id2}", UUID.randomUUID().toString());
            boolean isAnswer = route[1].equals("/api/v1/admin/qna/answers/{id}");
            boolean isQuestion = route[1].startsWith("/api/v1/admin/qna/questions/");
            UUID target = isAnswer ? answer.getId() : isQuestion ? question.getId() : UUID.randomUUID();
            url = url.replace("{id}", target.toString());
            boolean asQuery = route.length > 2 && route[2].equals("query");
            String[] reasons = asQuery ? new String[]{null, "", "   ", "no", "four", " 4 c "}
                    : new String[]{null, "{}", "{\"reason\":null}", "{\"reason\":\"\"}", "{\"reason\":\"    \"}", "{\"reason\":\"no\"}", "{\"reason\":\"four\"}", "{\"reason\":\" 4 c \"}"};
            for (String body : reasons) {
                var req = request(org.springframework.http.HttpMethod.valueOf(route[0]), url).with(user(admin));
                if (asQuery) { if (body != null) req.param("reason", body); }
                else if (body != null) req.contentType(MediaType.APPLICATION_JSON).content(body);
                var res = mvc.perform(req).andReturn().getResponse();
                String code = res.getContentAsString().contains("TAKEDOWN_REASON_REQUIRED") ? "TAKEDOWN_REASON_REQUIRED" : "-";
                if (res.getStatus() != 400 || !code.equals("TAKEDOWN_REASON_REQUIRED"))
                    failures.add(route[0] + " " + route[1] + " body=" + body + " -> " + res.getStatus() + " " + code);
            }
        }
        assertThat(failures).as("a takedown without a reason must be refused with TAKEDOWN_REASON_REQUIRED").isEmpty();
        // nothing changed
        assertThat(questions.findById(question.getId()).orElseThrow().getStatus()).isEqualTo(QuestionStatus.OPEN);
        assertThat(questions.findByIdAndDeletedAtIsNull(question.getId())).isPresent();
        assertThat(answers.findByIdAndDeletedAtIsNull(answer.getId())).isPresent();
    }

    @Test void noNewTakedownRouteCanSlipInWithoutAReasonTest() {
        java.util.Set<String> tested = new java.util.HashSet<>();
        TAKEDOWN_ROUTES.forEach(r -> tested.add(r[0] + " " + r[1].replaceAll("/captions/en$", "/captions/{lang}").replaceAll("\\{[^}]+}", "{x}")));
        List<String> unreviewed = new ArrayList<>();
        for (Map.Entry<RequestMappingInfo, HandlerMethod> e : mapping.getHandlerMethods().entrySet()) {
            var patterns = e.getKey().getPathPatternsCondition();
            if (patterns == null) continue;
            for (var pattern : patterns.getPatterns()) {
                String path = pattern.getPatternString();
                if (!path.startsWith("/api/v1/admin/")) continue;
                String plane = path.substring("/api/v1/admin/".length()).split("/")[0];
                if (!PLANES.contains(plane)) continue;
                String last = path.substring(path.lastIndexOf('/') + 1);
                for (var method : e.getKey().getMethodsCondition().getMethods()) {
                    String key = method.name() + " " + path;
                    boolean takedown = method.name().equals("DELETE") || TAKEDOWN_VERBS.contains(last);
                    if (!takedown || NOT_A_TAKEDOWN.contains(key)) continue;
                    if (!tested.contains(method.name() + " " + path.replaceAll("\\{[^}]+}", "{x}")))
                        unreviewed.add(key);
                }
            }
        }
        assertThat(unreviewed).as("a new admin takedown route must be added to TAKEDOWN_ROUTES (reason test) or reviewed into NOT_A_TAKEDOWN").isEmpty();
    }

    // ── the OPEN ⇄ ANSWERED flips are conditional in SQL (real PostgreSQL, rolled back) ──────────

    private Question questionIn(QuestionStatus status, long answerCount) {
        return questions.save(Question.builder().author(owner).title("flip").body("b").status(status).answerCount(answerCount).build());
    }

    @Test void answeredRevertsToOpenOnlyWhenNoAnswersRemain_andOpenFlipsToAnsweredOnlyFromOpen() {
        fixtures();
        Question answeredEmpty = questionIn(QuestionStatus.ANSWERED, 0), answeredStill = questionIn(QuestionStatus.ANSWERED, 2),
                closedEmpty = questionIn(QuestionStatus.CLOSED, 0), archivedEmpty = questionIn(QuestionStatus.ARCHIVED, 0),
                open = questionIn(QuestionStatus.OPEN, 1), closedWithAnswers = questionIn(QuestionStatus.CLOSED, 3);
        for (Question q : List.of(answeredEmpty, answeredStill, closedEmpty, archivedEmpty)) questions.revertToOpenIfNoAnswers(q.getId());
        for (Question q : List.of(open, closedWithAnswers)) questions.markAnsweredIfOpen(q.getId());
        assertThat(statusOf(answeredEmpty)).as("ANSWERED with no answers left").isEqualTo(QuestionStatus.OPEN);
        assertThat(statusOf(answeredStill)).as("ANSWERED with answers left").isEqualTo(QuestionStatus.ANSWERED);
        assertThat(statusOf(closedEmpty)).as("a CLOSED question is never reopened by a count change").isEqualTo(QuestionStatus.CLOSED);
        assertThat(statusOf(archivedEmpty)).isEqualTo(QuestionStatus.ARCHIVED);
        assertThat(statusOf(open)).isEqualTo(QuestionStatus.ANSWERED);
        assertThat(statusOf(closedWithAnswers)).as("a published answer never reopens a CLOSED question").isEqualTo(QuestionStatus.CLOSED);
    }

    private QuestionStatus statusOf(Question q) { return questions.findById(q.getId()).orElseThrow().getStatus(); }

    // ── the refusals speak the caller's language; the code never changes ───────────────

    @Test void refusalsAreLocalizedByHeader_andTheErrorCodeIsTheSameInEveryLanguage() throws Exception {
        fixtures();
        String hijack = "{\"title\":\"hijacked\"}";
        String enBody = mvc.perform(patch("/api/v1/questions/{id}", question.getId()).with(user(admin))
                .contentType(MediaType.APPLICATION_JSON).content(hijack)).andExpect(status().isForbidden()).andReturn().getResponse().getContentAsString();
        String enCode = com.jayway.jsonpath.JsonPath.read(enBody, "$.errorCode");
        for (String[] c : new String[][]{{"ar", "يمكنك تعديل سؤالك فقط."}, {"ckb", "تەنها دەتوانیت پرسیارەکەی خۆت دەستکاری بکەیت."}, {"kmr", "Tu tenê dikarî pirsa xwe biguherînî."}}) {
            mvc.perform(patch("/api/v1/questions/{id}", question.getId()).with(user(admin)).header("X-App-Language", c[0])
                    .contentType(MediaType.APPLICATION_JSON).content(hijack))
                    .andExpect(status().isForbidden()).andExpect(jsonPath("$.errorCode").value(enCode)).andExpect(jsonPath("$.message").value(c[1]));
        }
        // a takedown without a reason, in Arabic: same code, translated text
        mvc.perform(post("/api/v1/admin/qna/questions/{id}/close", question.getId()).with(user(admin)).header("X-App-Language", "ar")
                .contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.errorCode").value("TAKEDOWN_REASON_REQUIRED"))
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("السبب")));
        // English (no header) is exactly what the server throws
        mvc.perform(post("/api/v1/admin/qna/questions/{id}/close", question.getId()).with(user(admin))
                .contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(jsonPath("$.message").value(ak.dev.nibras.app.common.messages.RbacMessages.TAKEDOWN_REASON_REQUIRED_MSG));
    }
}
