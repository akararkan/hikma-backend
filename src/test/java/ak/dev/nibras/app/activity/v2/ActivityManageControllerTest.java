package ak.dev.nibras.app.activity.v2;

import ak.dev.nibras.app.common.cache.RateLimiter;
import ak.dev.nibras.app.common.exception.GlobalExceptionHandler;
import ak.dev.nibras.app.common.exception.RateLimitExceededException;
import ak.dev.nibras.app.user.entity.User;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.method.annotation.AuthenticationPrincipalArgumentResolver;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.RequestBuilder;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.hamcrest.Matchers.hasItem;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/**
 * The manage endpoints over HTTP (standalone MVC): private headers on every answer including errors, 401 without a user, 429 with
 * Retry-After, the bulk bucket, the exact wire shapes of the contract, and a {@code userId} anywhere is never read.
 */
class ActivityManageControllerTest {

    final UUID me = UUID.randomUUID(), other = UUID.randomUUID();
    final ManageQueryService queries = mock(ManageQueryService.class);
    final ManageBulkService bulk = mock(ManageBulkService.class);
    final RateLimiter limiter = mock(RateLimiter.class);
    final MockMvc mvc = MockMvcBuilders
            .standaloneSetup(new ActivityManageController(queries, bulk, limiter))
            .setCustomArgumentResolvers(new AuthenticationPrincipalArgumentResolver())
            .setControllerAdvice(new GlobalExceptionHandler())
            .build();
    static final String BASE = "/api/v1/users/me/activity/manage";

    @BeforeEach void signIn() {
        User u = new User();
        u.setId(me);
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(u, null, List.of()));
        when(queries.summary(me)).thenReturn(new ManageDtos.Summary(new java.util.LinkedHashMap<>(Map.of("posts", 24L)), 10_000, "t"));
        when(queries.list(eq(me), any(), any())).thenReturn(new ManageDtos.Page(List.of(), null, "t"));
    }

    @AfterEach void signOut() { SecurityContextHolder.clearContext(); }

    private ResultActions expectPrivate(RequestBuilder rb) throws Exception {
        return mvc.perform(rb)
                .andExpect(header().string("Cache-Control", "private, no-store"))
                .andExpect(header().stringValues("Vary", hasItem("Authorization")));
    }

    @Test void readsAnswerThePrivateWireShapes() throws Exception {
        expectPrivate(get(BASE + "/summary")).andExpect(status().isOk())
                .andExpect(jsonPath("$.counts.posts").value(24)).andExpect(jsonPath("$.countCap").value(10_000))
                .andExpect(jsonPath("$.serverTime").value("t"));
        for (String tab : List.of("posts", "comments", "likes")) {
            expectPrivate(get(BASE + "/" + tab)).andExpect(status().isOk())
                    .andExpect(jsonPath("$.items").isArray())
                    .andExpect(jsonPath("$.nextCursor").value(org.hamcrest.Matchers.nullValue()))
                    .andExpect(jsonPath("$.serverTime").value("t"));
        }
        verify(queries).list(eq(me), eq(ActivityCategory.MY_POSTS), any());
        verify(queries).list(eq(me), eq(ActivityCategory.MY_COMMENTS), any());
        verify(queries).list(eq(me), eq(ActivityCategory.MY_LIKES), any());
    }

    @Test void queryParametersReachTheServiceAndAUserIdIsNeverRead() throws Exception {
        expectPrivate(get(BASE + "/likes").param("type", "comment").param("sort", "asc").param("from", "2026-12-01T00:00:00Z")
                .param("to", "2026-12-31T00:00:00Z").param("cursor", "abc").param("limit", "10").param("userId", other.toString()))
                .andExpect(status().isOk());
        ArgumentCaptor<ManageQueryService.ListRequest> c = ArgumentCaptor.forClass(ManageQueryService.ListRequest.class);
        verify(queries).list(eq(me), eq(ActivityCategory.MY_LIKES), c.capture());
        assertEquals(new ManageQueryService.ListRequest("abc", 10, "comment", "2026-12-01T00:00:00Z", "2026-12-31T00:00:00Z", "asc"), c.getValue());
        verify(queries, never()).list(eq(other), any(), any());
    }

    @Test void bulkCallsActOnTheSessionUserEvenWhenTheBodyNamesAnother() throws Exception {
        UUID id = UUID.randomUUID();
        when(bulk.deletePosts(eq(me), any())).thenReturn(new ManageDtos.BulkResult(1, 0, List.of(id.toString()), List.of(id.toString())));
        expectPrivate(post(BASE + "/posts/delete").contentType(MediaType.APPLICATION_JSON)
                .content("{\"ids\":[\"" + id + "\"],\"userId\":\"" + other + "\",\"authorId\":\"" + other + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.done").value(1)).andExpect(jsonPath("$.skipped").value(0))
                .andExpect(jsonPath("$.doneIds[0]").value(id.toString())).andExpect(jsonPath("$.restorableIds[0]").value(id.toString()));
        verify(bulk).deletePosts(me, List.of(id.toString()));
        verify(bulk, never()).deletePosts(eq(other), any());
        verify(limiter).check(eq("activity-bulk"), eq(me), eq(10), eq(Duration.ofMinutes(1)));
    }

    @Test void everyBulkRouteUsesTheOneBulkBucketAndTheContractShapes() throws Exception {
        UUID id = UUID.randomUUID();
        when(bulk.restorePosts(eq(me), any())).thenReturn(new ManageDtos.BulkResult(1, 0, List.of(id.toString()), null));
        when(bulk.deleteComments(eq(me), any())).thenReturn(new ManageDtos.BulkResult(0, 1, List.of(), null));
        when(bulk.removeLikes(eq(me), any())).thenReturn(new ManageDtos.LikeBulkResult(1, 0,
                List.of(new ManageDtos.LikeDone(id.toString(), "post", "2026-12-20T10:00:00.123Z"))));
        when(bulk.restoreLikes(eq(me), any())).thenReturn(new ManageDtos.LikeBulkResult(1, 0, null));
        expectPrivate(post(BASE + "/posts/restore").contentType(MediaType.APPLICATION_JSON).content("{\"ids\":[\"" + id + "\"]}"))
                .andExpect(jsonPath("$.doneIds[0]").value(id.toString())).andExpect(jsonPath("$.restorableIds").doesNotExist());
        expectPrivate(post(BASE + "/comments/delete").contentType(MediaType.APPLICATION_JSON).content("{\"ids\":[\"" + id + "\"]}"))
                .andExpect(jsonPath("$.skipped").value(1));
        expectPrivate(post(BASE + "/likes/remove").contentType(MediaType.APPLICATION_JSON)
                .content("{\"items\":[{\"id\":\"" + id + "\",\"kind\":\"post\"}]}"))
                .andExpect(jsonPath("$.doneItems[0].likedAt").value("2026-12-20T10:00:00.123Z"))
                .andExpect(jsonPath("$.doneItems[0].kind").value("post"));
        expectPrivate(post(BASE + "/likes/restore").contentType(MediaType.APPLICATION_JSON)
                .content("{\"items\":[{\"id\":\"" + id + "\",\"kind\":\"post\",\"likedAt\":\"2026-12-20T10:00:00.123Z\"}]}"))
                .andExpect(jsonPath("$.done").value(1)).andExpect(jsonPath("$.doneItems").doesNotExist());
        verify(limiter, times(4)).check(eq("activity-bulk"), eq(me), eq(10), eq(Duration.ofMinutes(1)));
        verify(limiter, never()).check(eq("post-delete"), any(), anyInt(), any());
        verify(limiter, never()).check(eq("post-restore"), any(), anyInt(), any());
    }

    @Test void validationErrorsKeepTheMachineCodesAndStayPrivate() throws Exception {
        when(bulk.deleteComments(eq(me), any())).thenThrow(ActivityErrors.tooManyIds(100));
        expectPrivate(post(BASE + "/comments/delete").contentType(MediaType.APPLICATION_JSON).content("{\"ids\":[]}"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.errorCode").value("TOO_MANY_IDS"));
        when(bulk.deletePosts(eq(me), any())).thenThrow(ActivityErrors.invalidId("An id is not valid."));
        expectPrivate(post(BASE + "/posts/delete").contentType(MediaType.APPLICATION_JSON).content("{\"ids\":[\"x\"]}"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.errorCode").value("INVALID_ID"));
        when(bulk.deletePosts(eq(me), isNull())).thenCallRealMethod();
        doThrow(ActivityErrors.invalidCursor()).when(queries).list(eq(me), eq(ActivityCategory.MY_POSTS), any());
        expectPrivate(get(BASE + "/posts").param("cursor", "junk")).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errorCode").value("INVALID_CURSOR"));
        doThrow(ActivityErrors.invalidRange("sort must be desc or asc.")).when(queries).list(eq(me), eq(ActivityCategory.MY_LIKES), any());
        expectPrivate(get(BASE + "/likes").param("sort", "relevant")).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errorCode").value("INVALID_RANGE"));
        expectPrivate(post(BASE + "/posts/delete").contentType(MediaType.APPLICATION_JSON).content("not json")).andExpect(status().isBadRequest());
    }

    @Test void rateLimitedIs429WithRetryAfterForReadsAndBulk() throws Exception {
        doThrow(new RateLimitExceededException("activity-read", 17)).when(limiter).check(eq("activity-read"), eq(me), anyInt(), any());
        expectPrivate(get(BASE + "/likes")).andExpect(status().isTooManyRequests())
                .andExpect(header().string("Retry-After", "17")).andExpect(jsonPath("$.errorCode").value("RATE_LIMITED"));
        doThrow(new RateLimitExceededException("activity-bulk", 42)).when(limiter).check(eq("activity-bulk"), eq(me), anyInt(), any());
        expectPrivate(post(BASE + "/posts/delete").contentType(MediaType.APPLICATION_JSON).content("{\"ids\":[\"" + UUID.randomUUID() + "\"]}"))
                .andExpect(status().isTooManyRequests()).andExpect(header().string("Retry-After", "42"));
        verify(queries, never()).list(any(), any(), any());
        verifyNoInteractions(bulk);
    }

    @Test void signedOutIs401AndTouchesNothing() throws Exception {
        SecurityContextHolder.clearContext();
        expectPrivate(get(BASE + "/summary")).andExpect(status().isUnauthorized());
        expectPrivate(get(BASE + "/posts")).andExpect(status().isUnauthorized());
        expectPrivate(post(BASE + "/posts/delete").contentType(MediaType.APPLICATION_JSON).content("{\"ids\":[]}")).andExpect(status().isUnauthorized());
        expectPrivate(post(BASE + "/likes/restore").contentType(MediaType.APPLICATION_JSON).content("{\"items\":[]}")).andExpect(status().isUnauthorized());
        verifyNoInteractions(queries, bulk);
    }

    @Test void theOldCategoryRouteIsNotShadowedByTheNewOnes() {
        // GET /{category} has one path segment, /manage/... has two: the two controllers cannot answer the same request.
        org.junit.jupiter.api.Assertions.assertTrue(ActivityCategory.of("manage").isEmpty());
    }
}
