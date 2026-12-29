package ak.dev.nibras.app.moderation.text.api;

import ak.dev.nibras.app.common.cache.RateLimiter;
import ak.dev.nibras.app.common.exception.GlobalExceptionHandler;
import ak.dev.nibras.app.common.exception.RateLimitExceededException;
import ak.dev.nibras.app.moderation.text.service.TextAppealService;
import ak.dev.nibras.app.moderation.text.service.TextModerationService;
import ak.dev.nibras.app.user.entity.User;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.time.Duration;
import java.util.List;
import java.util.UUID;

import static org.hamcrest.Matchers.hasKey;
import static org.hamcrest.Matchers.not;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** The contract of the four user endpoints: what they answer, what they never answer (score, reason, language), limits and the fail-open rule. */
class TextCheckControllerTest {

    private final UUID me = UUID.randomUUID();
    private final ak.dev.nibras.app.moderation.text.service.TextModelRigAccess rig = new ak.dev.nibras.app.moderation.text.service.TextModelRigAccess();
    private final RateLimiter limiter = Mockito.mock(RateLimiter.class);
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        User u = new User();
        u.setId(me);
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(u, null, List.of()));
        TextAppealService appeals = rig.appeals();
        mvc = MockMvcBuilders.standaloneSetup(new TextCheckController(rig.service(), appeals, limiter, rig.metrics())).setControllerAdvice(new GlobalExceptionHandler()).build();
    }

    @AfterEach
    void out() {
        SecurityContextHolder.clearContext();
    }

    private static String json(String surface, String text) {
        return "{\"surface\":\"" + surface + "\",\"text\":\"" + text + "\"}";
    }

    @Test
    void anOrdinaryTextIsAllowAndTheAnswerHasOnlyTheFiveFieldsAndIsNeverCached() throws Exception {
        rig.enforce();
        mvc.perform(post("/api/v1/moderation/text/check").contentType(MediaType.APPLICATION_JSON).content(json("comment", "a perfectly ordinary sentence for the check")))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", org.hamcrest.Matchers.containsString("no-store")))
                .andExpect(jsonPath("$.action").value("allow"))
                .andExpect(jsonPath("$.supportCard").value(false))
                .andExpect(jsonPath("$.appealable").value(false))
                .andExpect(jsonPath("$", not(hasKey("score"))))
                .andExpect(jsonPath("$", not(hasKey("reason"))))
                .andExpect(jsonPath("$", not(hasKey("reasons"))))
                .andExpect(jsonPath("$", not(hasKey("lang"))))
                .andExpect(jsonPath("$", not(hasKey("language"))))
                .andExpect(jsonPath("$", not(hasKey("category"))));
    }

    @Test
    void aBlockCarriesADecisionIdAndAnEscalationLooksTheSame() throws Exception {
        rig.enforce();
        rig.score(0.99);
        mvc.perform(post("/api/v1/moderation/text/check").contentType(MediaType.APPLICATION_JSON).content(json("comment", "a perfectly ordinary sentence for the check")))
                .andExpect(status().isOk()).andExpect(jsonPath("$.action").value("block")).andExpect(jsonPath("$.decisionId").isNotEmpty()).andExpect(jsonPath("$.appealable").value(true))
                .andExpect(jsonPath("$.messageKey").value("mod.block"));
        rig.score(0.01);
        rig.listed("minor_sexual");
        mvc.perform(post("/api/v1/moderation/text/check").contentType(MediaType.APPLICATION_JSON).content(json("bio", "a sentence " + rig.listedWord())))
                .andExpect(status().isOk()).andExpect(jsonPath("$.action").value("block")).andExpect(jsonPath("$.appealable").value(true));      // review fix, LOW 1: no oracle for child-safety hits
    }

    @Test
    void aNonEnforceModeAnswersAllowWithNoDecisionId() throws Exception {
        rig.score(0.99);
        mvc.perform(post("/api/v1/moderation/text/check").contentType(MediaType.APPLICATION_JSON).content(json("comment", "a perfectly ordinary sentence for the check")))
                .andExpect(status().isOk()).andExpect(jsonPath("$.action").value("allow")).andExpect(jsonPath("$.decisionId").doesNotExist());
    }

    @Test
    void badInputIs400InvalidTextWithTheEnvelopeAndNoEchoOfTheText() throws Exception {
        rig.enforce();
        for (String body : new String[]{json("comment", ""), json("comment", "x".repeat(6001)), json("chat", "hello there"), "{}", json("colour", "hello there")}) {
            mvc.perform(post("/api/v1/moderation/text/check").contentType(MediaType.APPLICATION_JSON).content(body))
                    .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_TEXT")).andExpect(jsonPath("$.errorCode").value("INVALID_TEXT"))
                    .andExpect(jsonPath("$.message").isString());
        }
        mvc.perform(post("/api/v1/moderation/text/check").contentType(MediaType.APPLICATION_JSON)).andExpect(status().isBadRequest());
    }

    @Test
    void aBrokenServiceFailsOpenWithAllow() throws Exception {
        rig.enforce();
        rig.modelThrows();
        rig.decisionsFail();
        TextModerationService broken = Mockito.mock(TextModerationService.class);
        Mockito.when(broken.check(any(), any(), any(), any())).thenThrow(new IllegalStateException("boom"));
        MockMvc m = MockMvcBuilders.standaloneSetup(new TextCheckController(broken, rig.appeals(), limiter, rig.metrics())).setControllerAdvice(new GlobalExceptionHandler()).build();
        m.perform(post("/api/v1/moderation/text/check").contentType(MediaType.APPLICATION_JSON).content(json("comment", "a perfectly ordinary sentence for the check")))
                .andExpect(status().isOk()).andExpect(jsonPath("$.action").value("allow"));
    }

    @Test
    void theLimitsAre30AMinuteAnd120AnHourAndAnExceededOneIs429() throws Exception {
        rig.enforce();
        mvc.perform(post("/api/v1/moderation/text/check").contentType(MediaType.APPLICATION_JSON).content(json("comment", "a perfectly ordinary sentence for the check"))).andExpect(status().isOk());
        Mockito.verify(limiter).check(eq("modtext-check-min"), eq(me), eq(30), eq(Duration.ofMinutes(1)));
        Mockito.verify(limiter).check(eq("modtext-check-hour"), eq(me), eq(120), eq(Duration.ofHours(1)));
        Mockito.doThrow(new RateLimitExceededException("modtext-check-min", 12)).when(limiter).check(eq("modtext-check-min"), any(), anyInt(), any());
        mvc.perform(post("/api/v1/moderation/text/check").contentType(MediaType.APPLICATION_JSON).content(json("comment", "a perfectly ordinary sentence for the check")))
                .andExpect(status().isTooManyRequests());
    }

    @Test
    void myDecisionsAndAppealsGoThroughTheSameAuthor() throws Exception {
        rig.enforce();
        rig.score(0.99);
        mvc.perform(post("/api/v1/moderation/text/check").contentType(MediaType.APPLICATION_JSON).content(json("comment", "a perfectly ordinary sentence for the check"))).andExpect(status().isOk());
        mvc.perform(get("/api/v1/moderation/my-decisions")).andExpect(status().isOk()).andExpect(header().string("Cache-Control", org.hamcrest.Matchers.containsString("no-store")))
                .andExpect(jsonPath("$.items").isArray());
        mvc.perform(post("/api/v1/moderation/appeals").contentType(MediaType.APPLICATION_JSON).content("{\"decisionId\":\"not-a-uuid\"}")).andExpect(status().isNotFound());
        mvc.perform(get("/api/v1/moderation/appeals/abc")).andExpect(status().isNotFound());
        mvc.perform(get("/api/v1/moderation/appeals/999")).andExpect(status().isNotFound());
    }

    @Test
    void withoutASignedInUserTheAnswerIs401() throws Exception {
        SecurityContextHolder.clearContext();
        mvc.perform(post("/api/v1/moderation/text/check").contentType(MediaType.APPLICATION_JSON).content(json("comment", "hello there friend"))).andExpect(status().isUnauthorized());
    }
}
