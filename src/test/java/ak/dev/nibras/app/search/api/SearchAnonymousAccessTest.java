package ak.dev.nibras.app.search.api;

import ak.dev.nibras.app.common.exception.GlobalExceptionHandler;
import ak.dev.nibras.app.search.SearchProperties;
import ak.dev.nibras.app.search.tag.AutoTagService;
import ak.dev.nibras.app.search.tag.TagService;
import ak.dev.nibras.app.user.entity.User;
import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Parameter;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/**
 * Anonymous callers (the filter chain is permissive by design, and {@code app.security.permit-all} turns method security off
 * locally) must get 401 {@code AUTH_REQUIRED} from member-only search / tag endpoints — never a NullPointerException → 500 — and
 * the optional-auth endpoints must keep answering anonymously.
 */
class SearchAnonymousAccessTest {

    final SearchService search = mock(SearchService.class);
    final SearchRateLimiter limiter = mock(SearchRateLimiter.class);
    final QueryLogService logs = mock(QueryLogService.class);
    final TagService tags = mock(TagService.class);
    final SearchProperties props = new SearchProperties();
    final SearchController sc = new SearchController(search, mock(SuggestionService.class), mock(TrendingService.class), logs,
            mock(FeedbackService.class), limiter, props);
    final TagPageController tc = new TagPageController(tags, search, mock(AutoTagService.class), props, limiter);
    final MockMvc mvc = MockMvcBuilders.standaloneSetup(sc, tc).setControllerAdvice(new GlobalExceptionHandler()).build();

    @Test void memberOnlyEndpointsAnswer401NotA500() throws Exception {
        mvc.perform(get("/api/v1/search/history")).andExpect(status().isUnauthorized()).andExpect(jsonPath("$.errorCode").value("AUTH_REQUIRED"));
        mvc.perform(delete("/api/v1/search/history")).andExpect(status().isUnauthorized());
        mvc.perform(delete("/api/v1/search/history").param("q", "olive")).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/v1/search/settings")).andExpect(status().isUnauthorized());
        mvc.perform(put("/api/v1/search/settings").contentType(MediaType.APPLICATION_JSON).content("{\"historyEnabled\":false}"))
                .andExpect(status().isUnauthorized());
        mvc.perform(post("/api/v1/tags/olive/follow")).andExpect(status().isUnauthorized());
        mvc.perform(delete("/api/v1/tags/olive/follow")).andExpect(status().isUnauthorized());
        verifyNoInteractions(logs, tags);   // nothing was read or written for an anonymous caller (and no 404 leak for follow)
    }

    @Test void optionalAuthEndpointsStillWorkAnonymously() throws Exception {
        when(limiter.allow(anyString(), any(), anyInt())).thenReturn(true);
        mvc.perform(get("/api/v1/search/trending")).andExpect(status().isOk());
        mvc.perform(get("/api/v1/search/suggest").param("q", "ol")).andExpect(status().isOk());
        mvc.perform(get("/api/v1/search/v2").param("q", "olive")).andExpect(status().isOk());
        verify(search).search(isNull(), any());
    }

    /**
     * Audit: every handler on the search and tag controllers that takes the signed-in {@link User} must either work with a null
     * viewer or refuse with 401 — never throw NullPointerException. New endpoints are covered automatically.
     */
    @Test void noHandlerDereferencesANullViewer() throws Exception {
        when(limiter.allow(anyString(), any(), anyInt())).thenReturn(true);
        int checked = 0;
        for (Object controller : List.of(sc, tc)) {
            for (Method m : controller.getClass().getDeclaredMethods()) {
                if (!java.lang.reflect.Modifier.isPublic(m.getModifiers())) continue;
                if (Arrays.stream(m.getParameterTypes()).noneMatch(User.class::equals)) continue;
                Object[] args = new Object[m.getParameterCount()];
                Parameter[] ps = m.getParameters();
                for (int i = 0; i < ps.length; i++) args[i] = sample(ps[i].getType());
                try {
                    m.invoke(controller, args);
                } catch (InvocationTargetException ite) {
                    Throwable t = ite.getCause();
                    assertFalse(t instanceof NullPointerException, m.getName() + " dereferences a null viewer: " + t);
                }
                checked++;
            }
        }
        assertTrue(checked >= 8, "expected to audit every viewer-taking handler, audited " + checked);
    }

    private Object sample(Class<?> t) {
        if (t == User.class) return null;
        if (t == String.class) return "olive";
        if (t == int.class || t == Integer.class) return 10;
        if (t == boolean.class || t == Boolean.class) return false;
        if (t == HttpServletRequest.class) return mock(HttpServletRequest.class);
        if (t == Map.class) return new HashMap<>();
        if (t == SearchDtos.FeedbackBatch.class) return new SearchDtos.FeedbackBatch(List.of());
        try { return mock(t); } catch (Exception e) { return null; }
    }
}
