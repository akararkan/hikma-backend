package ak.dev.nibras.app.moderation.text.api;

import ak.dev.nibras.app.admin.support.AdminAuditor;
import ak.dev.nibras.app.common.exception.GlobalExceptionHandler;
import ak.dev.nibras.app.moderation.text.config.TextModRoles;
import ak.dev.nibras.app.moderation.text.service.TextModelRigAccess;
import ak.dev.nibras.app.user.entity.User;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;
import org.springframework.http.MediaType;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;

import java.lang.reflect.Method;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** The admin API: the guard on every handler, the answers the admin client reads, two-person lexicon rule, config errors, audit without text. */
class AdminTextModerationControllerTest {

    private static final String BASE = "/api/v1/admin/moderation/text";
    private final UUID leadA = UUID.randomUUID(), leadB = UUID.randomUUID();
    private final TextModelRigAccess rig = new TextModelRigAccess();
    private final AdminAuditor auditor = Mockito.mock(AdminAuditor.class);
    private MockMvc mvc;

    private Authentication admin(UUID id) {
        User u = new User();
        u.setId(id);
        u.setUsername("user-" + id);
        return new UsernamePasswordAuthenticationToken(u, null, List.of(new SimpleGrantedAuthority("ROLE_ADMIN")));
    }

    private RequestPostProcessor as(UUID id) {
        Authentication a = admin(id);
        return req -> {
            SecurityContextHolder.getContext().setAuthentication(a);
            req.setUserPrincipal(a);
            return req;
        };
    }

    @BeforeEach
    void setUp() {
        mvc = MockMvcBuilders.standaloneSetup(rig.adminController(new TextModRoles(rig.props()), auditor)).setControllerAdvice(new GlobalExceptionHandler()).build();
    }

    @AfterEach
    void out() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void everyHandlerHasAPreAuthorizeAndTheClassRequiresAdmin() {
        assertThat(AdminTextModerationController.class.getAnnotation(PreAuthorize.class)).isNotNull();
        assertThat(AdminTextModerationController.class.getAnnotation(PreAuthorize.class).value()).contains("hasRole('ADMIN')");
        int handlers = 0;
        for (Method m : AdminTextModerationController.class.getDeclaredMethods()) {
            if (m.isAnnotationPresent(GetMapping.class) || m.isAnnotationPresent(PostMapping.class) || m.isAnnotationPresent(PutMapping.class)) {
                handlers++;
                boolean read = m.getName().equals("status") || m.getName().equals("stats");
                if (!read) assertThat(m.getAnnotation(PreAuthorize.class)).as("handler " + m.getName() + " names its allow-list").isNotNull();
                if (m.getAnnotation(PreAuthorize.class) != null) {
                    String v = m.getAnnotation(PreAuthorize.class).value();
                    assertThat(v).as(m.getName()).contains("hasRole('ADMIN')").contains("@textModRoles.");
                    assertThat(v).as("no retired role names").doesNotContain("MODERATOR").doesNotContain("LEAD").doesNotContain("CHILD_SAFETY");
                }
            }
        }
        assertThat(handlers).isEqualTo(16);
    }

    @Test
    void theAllowListsDecideWhoIsLeadAndWhoSeesChildSafety() {
        TextModRoles roles = new TextModRoles(rig.props());
        assertThat(roles.lead(admin(leadA))).as("an empty list means every ADMIN").isTrue();
        rig.props().setLeads(List.of(leadB.toString()));
        assertThat(roles.lead(admin(leadA))).isFalse();
        assertThat(roles.lead(admin(leadB))).isTrue();
        rig.props().setChildSafetyReviewers(List.of(leadA.toString()));
        assertThat(roles.childSafety(admin(leadA))).isTrue();
        assertThat(roles.childSafety(admin(leadB))).as("a lead is not automatically child safety").isFalse();
    }

    @Test
    void statusTellsTheClientWhatItNeedsAndNeverCaches() throws Exception {
        rig.enforce();
        rig.modelDown();
        mvc.perform(get(BASE + "/status").with(as(leadA))).andExpect(status().isOk()).andExpect(header().string("Cache-Control", containsString("no-store")))
                .andExpect(jsonPath("$.abilities.review").value(true)).andExpect(jsonPath("$.abilities.lead").value(true)).andExpect(jsonPath("$.abilities.childSafety").value(true))
                .andExpect(jsonPath("$.modes.comment").value("enforce")).andExpect(jsonPath("$.modelReady").value(false)).andExpect(jsonPath("$.configVersion").isNumber())
                .andExpect(jsonPath("$.queue.p1.count").value(0)).andExpect(jsonPath("$.queue.p3.oldestMinutes").value(0)).andExpect(jsonPath("$.appealsOpen").value(0))
                .andExpect(jsonPath("$.overturn").isArray()).andExpect(jsonPath("$.hashKeyEphemeral").value(false)).andExpect(jsonPath("$.supportCardEnabled").value(false));
    }

    @Test
    void aWordNeedsASecondPersonAndTheIdsAreOpaqueStrings() throws Exception {
        String entry = "{\"term\":\"alphaword\",\"lang\":\"any\",\"category\":\"harassment\",\"severity\":2,\"match\":\"word\"}";
        mvc.perform(post(BASE + "/lexicon").with(as(leadA)).contentType(MediaType.APPLICATION_JSON).content(entry)).andExpect(status().isCreated()).andExpect(jsonPath("$.id").value("p1"));
        mvc.perform(get(BASE + "/lexicon?state=pending").with(as(leadA))).andExpect(status().isOk()).andExpect(jsonPath("$.items[0].id").value("p1"))
                .andExpect(jsonPath("$.items[0].authoredByMe").value(true)).andExpect(jsonPath("$.items[0].state").value("pending")).andExpect(jsonPath("$.items[0].match").value("word"));
        mvc.perform(post(BASE + "/lexicon/p1/approve").with(as(leadA))).andExpect(status().isForbidden());
        mvc.perform(get(BASE + "/lexicon?state=pending").with(as(leadB))).andExpect(jsonPath("$.items[0].authoredByMe").value(false));
        mvc.perform(post(BASE + "/lexicon/p1/approve").with(as(leadB))).andExpect(status().isOk()).andExpect(jsonPath("$.ok").value(true));
        mvc.perform(get(BASE + "/lexicon?state=active").with(as(leadB))).andExpect(jsonPath("$.items[0].id").value(org.hamcrest.Matchers.matchesPattern("l\\d+"))).andExpect(jsonPath("$.items[0].approverId").value(leadB.toString()));
        String lid = com.jayway.jsonpath.JsonPath.read(mvc.perform(get(BASE + "/lexicon?state=active").with(as(leadB))).andReturn().getResponse().getContentAsString(), "$.items[0].id");
        mvc.perform(post(BASE + "/lexicon/" + lid + "/disable").with(as(leadB))).andExpect(status().isOk());
        mvc.perform(get(BASE + "/lexicon?state=disabled").with(as(leadB))).andExpect(jsonPath("$.items[0].id").value(lid));
        mvc.perform(post(BASE + "/lexicon/p1/approve").with(as(leadB))).andExpect(status().isConflict());
        mvc.perform(get(BASE + "/lexicon?state=weird").with(as(leadB))).andExpect(status().isBadRequest());
    }

    @Test
    void everyChangeIsAuditedWithoutTheWord() throws Exception {
        String entry = "{\"term\":\"alphaword\",\"lang\":\"any\",\"category\":\"harassment\",\"severity\":2,\"match\":\"word\"}";
        mvc.perform(post(BASE + "/lexicon").with(as(leadA)).contentType(MediaType.APPLICATION_JSON).content(entry)).andExpect(status().isCreated());
        mvc.perform(post(BASE + "/lexicon/p1/approve").with(as(leadB))).andExpect(status().isOk());
        mvc.perform(post(BASE + "/stop-everything").with(as(leadB)).contentType(MediaType.APPLICATION_JSON).content("{\"reason\":\"drill\"}")).andExpect(status().isOk());
        ArgumentCaptor<String> detail = ArgumentCaptor.forClass(String.class), action = ArgumentCaptor.forClass(String.class);
        Mockito.verify(auditor, Mockito.times(3)).record(Mockito.any(), Mockito.eq("TEXT_MODERATION"), Mockito.any(), action.capture(), detail.capture());
        assertThat(action.getAllValues()).containsExactly("TEXT_MOD_LEXICON_PROPOSE", "TEXT_MOD_LEXICON_APPROVE", "TEXT_MOD_STOP_EVERYTHING");
        assertThat(String.join(" ", detail.getAllValues())).doesNotContain("alphaword");
    }

    @Test
    void importAndTestFollowTheLimits() throws Exception {
        StringBuilder big = new StringBuilder("{\"entries\":[");
        for (int i = 0; i < 20001; i++) big.append(i == 0 ? "" : ",").append("{\"term\":\"w").append(i).append("abc\",\"lang\":\"any\",\"category\":\"profanity\",\"severity\":1,\"match\":\"word\"}");
        big.append("]}");
        mvc.perform(post(BASE + "/lexicon/import").with(as(leadA)).contentType(MediaType.APPLICATION_JSON).content(big.toString())).andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("size"));
        mvc.perform(post(BASE + "/lexicon/import").with(as(leadA)).contentType(MediaType.APPLICATION_JSON)
                .content("{\"entries\":[{\"term\":\"fineone\",\"lang\":\"any\",\"category\":\"hate\",\"severity\":1,\"match\":\"word\"}]}")).andExpect(status().isOk()).andExpect(jsonPath("$.created").value(1));
        mvc.perform(post(BASE + "/lexicon/test").with(as(leadA)).contentType(MediaType.APPLICATION_JSON)
                .content("{\"candidates\":[{\"term\":\"riverbank\"}],\"allowed\":[\"a plain line\",\"on the riverbank\"]}")).andExpect(status().isOk())
                .andExpect(jsonPath("$.ok").value(false)).andExpect(jsonPath("$.collisions[0].candidate").value(0)).andExpect(jsonPath("$.collisions[0].line").value(1));
    }

    /** Review fix LOW 4: a PUT that leaves out guardAllUncovered keeps the value it has (it used to switch it on silently). */
    @Test
    void aConfigPutWithoutGuardAllUncoveredKeepsTheCurrentValue() throws Exception {
        mvc.perform(put(BASE + "/config").with(as(leadA)).contentType(MediaType.APPLICATION_JSON)
                .content("{\"expectedVersion\":1,\"surfaces\":{},\"strikeDays\":90,\"guardAllUncovered\":false,\"guardFrom\":0.5}")).andExpect(status().isOk());
        mvc.perform(put(BASE + "/config").with(as(leadA)).contentType(MediaType.APPLICATION_JSON)
                .content("{\"expectedVersion\":2,\"surfaces\":{},\"strikeDays\":90,\"guardFrom\":0.5}")).andExpect(status().isOk());
        mvc.perform(get(BASE + "/config").with(as(leadA))).andExpect(jsonPath("$.guardAllUncovered").value(false));
    }

    @Test
    void configIsReadAndChangedWithTheVersionCheckAndTheThresholdRules() throws Exception {
        mvc.perform(get(BASE + "/config").with(as(leadA))).andExpect(status().isOk()).andExpect(jsonPath("$.configVersion").value(1)).andExpect(jsonPath("$.surfaces.comment.mode").value("off"))
                .andExpect(jsonPath("$.surfaces.comment.rolloutPercent").value(0)).andExpect(jsonPath("$.strikeDays").value(90)).andExpect(jsonPath("$.thresholds.public.strong").exists())
                .andExpect(jsonPath("$.history").isArray());
        mvc.perform(put(BASE + "/config").with(as(leadA)).contentType(MediaType.APPLICATION_JSON)
                .content("{\"expectedVersion\":1,\"surfaces\":{\"comment\":{\"mode\":\"shadow\",\"rolloutPercent\":0}},\"strikeDays\":90,\"guardAllUncovered\":true,\"guardFrom\":0.5}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.configVersion").value(2));
        mvc.perform(put(BASE + "/config").with(as(leadA)).contentType(MediaType.APPLICATION_JSON)
                .content("{\"expectedVersion\":1,\"surfaces\":{},\"strikeDays\":90,\"guardAllUncovered\":true,\"guardFrom\":0.5}")).andExpect(status().isConflict());
        mvc.perform(put(BASE + "/config").with(as(leadA)).contentType(MediaType.APPLICATION_JSON)
                .content("{\"expectedVersion\":2,\"surfaces\":{\"comment\":{\"mode\":\"loud\",\"rolloutPercent\":0}},\"strikeDays\":90,\"guardAllUncovered\":true,\"guardFrom\":0.5}"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("mode")).andExpect(jsonPath("$.message").isString());
        mvc.perform(put(BASE + "/config").with(as(leadA)).contentType(MediaType.APPLICATION_JSON)
                .content("{\"expectedVersion\":2,\"surfaces\":{},\"strikeDays\":90,\"guardAllUncovered\":true,\"guardFrom\":0.5,\"thresholds\":{\"public\":{}}}"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("CALIBRATION_REPORT_REQUIRED"));
        mvc.perform(put(BASE + "/config").with(as(leadA)).contentType(MediaType.APPLICATION_JSON)
                .content("{\"expectedVersion\":2,\"surfaces\":{},\"strikeDays\":90,\"guardAllUncovered\":true,\"guardFrom\":0.5,\"calibrationReport\":true,\"thresholds\":{\"public\":{}}}"))
                .andExpect(status().isBadRequest());
        mvc.perform(put(BASE + "/config").with(as(leadA)).contentType(MediaType.APPLICATION_JSON).content("{\"surfaces\":{}}")).andExpect(status().isBadRequest());
    }

    @Test
    void stopEverythingSaysHowLongItTakes() throws Exception {
        rig.enforce();
        mvc.perform(post(BASE + "/stop-everything").with(as(leadA)).contentType(MediaType.APPLICATION_JSON).content("{\"reason\":\"a drill\"}")).andExpect(status().isOk())
                .andExpect(jsonPath("$.ok").value(true)).andExpect(jsonPath("$.effectiveWithinSeconds").value(60));
        mvc.perform(get(BASE + "/status").with(as(leadA))).andExpect(jsonPath("$.modes.comment").value("lexicon_only")).andExpect(jsonPath("$.modes.chat").value("lexicon_only"));
    }

    @Test
    void theQueueAndAppealsAnswerInTheShapeOfTheClientAndTheLegalHoldIsForChildSafetyOnly() throws Exception {
        rig.enforce();
        rig.score(0.99);
        rig.saveReviewed(UUID.randomUUID());
        mvc.perform(get(BASE + "/queue").with(as(leadA))).andExpect(status().isOk()).andExpect(jsonPath("$.items[0].id").isString()).andExpect(jsonPath("$.items[0].priority").value(2))
                .andExpect(jsonPath("$.items[0].lang").value("en")).andExpect(jsonPath("$.items[0].surface").value("comment")).andExpect(jsonPath("$.items[0].action").value("block"))
                .andExpect(jsonPath("$.items[0].text").isString()).andExpect(jsonPath("$.items[0].signals.scoreBucket").value(9)).andExpect(jsonPath("$.nextCursor").doesNotExist());
        mvc.perform(post(BASE + "/queue/1/resolve").with(as(leadA)).contentType(MediaType.APPLICATION_JSON).content("{\"result\":\"upheld\",\"note\":\"ok\"}")).andExpect(status().isOk())
                .andExpect(jsonPath("$.ok").value(true));
        mvc.perform(post(BASE + "/queue/1/resolve").with(as(leadA)).contentType(MediaType.APPLICATION_JSON).content("{\"result\":\"upheld\"}")).andExpect(status().isConflict());
        mvc.perform(post(BASE + "/queue/abc/resolve").with(as(leadA)).contentType(MediaType.APPLICATION_JSON).content("{\"result\":\"upheld\"}")).andExpect(status().isNotFound());
        mvc.perform(post(BASE + "/queue/1/resolve").with(as(leadA)).contentType(MediaType.APPLICATION_JSON).content("{\"result\":\"maybe\"}")).andExpect(status().is4xxClientError());
        mvc.perform(get(BASE + "/appeals").with(as(leadA))).andExpect(status().isOk()).andExpect(jsonPath("$.items").isArray());
        rig.props().setChildSafetyReviewers(List.of(leadB.toString()));
        mvc.perform(post(BASE + "/queue/1/legal-hold").with(as(leadA)).contentType(MediaType.APPLICATION_JSON).content("{\"hold\":true}")).andExpect(status().isForbidden());
        mvc.perform(post(BASE + "/queue/1/legal-hold").with(as(leadB)).contentType(MediaType.APPLICATION_JSON).content("{\"hold\":true}")).andExpect(status().isOk());
    }
}
