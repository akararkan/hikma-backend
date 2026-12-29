package ak.dev.nibras.app.activity.v2;

import ak.dev.nibras.app.common.cache.RateLimiter;
import ak.dev.nibras.app.common.exception.GlobalExceptionHandler;
import ak.dev.nibras.app.common.exception.RateLimitExceededException;
import ak.dev.nibras.app.user.entity.User;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.method.annotation.AuthenticationPrincipalArgumentResolver;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.RequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.hamcrest.Matchers.hasItem;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** Every new endpoint answers {@code Cache-Control: private, no-store} and {@code Vary: Authorization}, errors included. */
class ActivityV2ControllerHeadersTest {

    final UUID me = UUID.randomUUID();
    final ActivityQueryService queries = mock(ActivityQueryService.class);
    final ActivityRemovalService removals = mock(ActivityRemovalService.class);
    final ActivitySettingsService settings = mock(ActivitySettingsService.class);
    final ActivityViewRecorder recorder = mock(ActivityViewRecorder.class);
    final RateLimiter limiter = mock(RateLimiter.class);
    final MockMvc mvc = MockMvcBuilders
            .standaloneSetup(new ActivityV2Controller(queries, removals, settings, recorder, limiter))
            .setCustomArgumentResolvers(new AuthenticationPrincipalArgumentResolver())
            .setControllerAdvice(new GlobalExceptionHandler())
            .build();

    static final String BASE = "/api/v1/users/me/activity";

    @BeforeEach void signIn() {
        User u = new User();
        u.setId(me);
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(u, null, List.of()));
        when(queries.summary(me)).thenReturn(new ActivityDtos.Summary(Map.of("reels", 0L), 10_000, false, null, "t"));
        when(queries.list(eq(me), any(), any())).thenReturn(new ActivityDtos.Page(List.of(), null, "t"));
        when(settings.get(me)).thenReturn(ActivityDtos.Settings.DEFAULT);
        when(settings.update(eq(me), any())).thenReturn(ActivityDtos.Settings.DEFAULT);
    }

    @AfterEach void signOut() { SecurityContextHolder.clearContext(); }

    private ResultActions expectPrivate(RequestBuilder rb) throws Exception {
        return mvc.perform(rb)
                .andExpect(header().string("Cache-Control", "private, no-store"))
                .andExpect(header().stringValues("Vary", hasItem("Authorization")));
    }

    @Test void successResponsesArePrivate() throws Exception {
        expectPrivate(get(BASE + "/summary")).andExpect(status().isOk())
                .andExpect(jsonPath("$.countCap").value(10_000))
                .andExpect(jsonPath("$.autoDeleteDays").value(org.hamcrest.Matchers.nullValue()));
        for (String c : List.of("reels", "posts", "likes", "comments", "searches")) {
            expectPrivate(get(BASE + "/" + c)).andExpect(status().isOk())
                    .andExpect(jsonPath("$.items").isArray())
                    .andExpect(jsonPath("$.nextCursor").value(org.hamcrest.Matchers.nullValue()));
        }
        expectPrivate(get(BASE + "/settings")).andExpect(status().isOk());
        expectPrivate(put(BASE + "/settings").contentType(MediaType.APPLICATION_JSON)
                .content("{\"historyPaused\":false,\"autoDeleteDays\":null}")).andExpect(status().isOk())
                .andExpect(jsonPath("$.autoDeleteDays").value(org.hamcrest.Matchers.nullValue()));
        expectPrivate(post(BASE + "/events").contentType(MediaType.APPLICATION_JSON).content("{\"events\":[]}"))
                .andExpect(status().isAccepted());
        expectPrivate(delete(BASE + "/likes/" + UUID.randomUUID())).andExpect(status().isNoContent());
    }

    @Test void errorResponsesArePrivateToo() throws Exception {
        doThrow(ActivityErrors.invalidCursor()).when(queries).list(eq(me), eq(ActivityCategory.REELS), any());
        expectPrivate(get(BASE + "/reels").param("cursor", "junk")).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errorCode").value("INVALID_CURSOR"));
        doThrow(ActivityErrors.notFound()).when(removals).remove(eq(me), eq(ActivityCategory.COMMENTS), anyString());
        expectPrivate(delete(BASE + "/comments/" + UUID.randomUUID())).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.errorCode").value("NOT_FOUND"));
        expectPrivate(get(BASE + "/stories")).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.errorCode").value("NOT_FOUND"));
        doThrow(ActivityErrors.invalidRange("x")).when(settings).update(eq(me), any());
        expectPrivate(put(BASE + "/settings").contentType(MediaType.APPLICATION_JSON).content("{\"autoDeleteDays\":7}"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.errorCode").value("INVALID_RANGE"));
    }

    @Test void rateLimitedIs429WithRetryAfter() throws Exception {
        doThrow(new RateLimitExceededException("activity-read", 17)).when(limiter)
                .check(eq("activity-read"), eq(me), anyInt(), any());
        expectPrivate(get(BASE + "/likes")).andExpect(status().isTooManyRequests())
                .andExpect(header().string("Retry-After", "17"))
                .andExpect(jsonPath("$.errorCode").value("RATE_LIMITED"));
        verify(queries, never()).list(any(), any(), any());
    }

    @Test void signedOutIs401AndStillPrivate() throws Exception {
        SecurityContextHolder.clearContext();
        expectPrivate(get(BASE + "/summary")).andExpect(status().isUnauthorized());
        verifyNoInteractions(queries);
    }

    @Test void timesAreIsoUtcWithMilliseconds() {
        org.junit.jupiter.api.Assertions.assertEquals("2026-12-24T07:12:09.000Z",
                ActivityHttp.iso(Instant.parse("2026-12-24T07:12:09Z")));
    }
}
