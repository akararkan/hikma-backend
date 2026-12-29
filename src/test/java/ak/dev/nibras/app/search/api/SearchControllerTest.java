package ak.dev.nibras.app.search.api;

import ak.dev.nibras.app.common.exception.AppException;
import ak.dev.nibras.app.search.SearchProperties;
import ak.dev.nibras.app.search.api.SearchDtos.*;
import ak.dev.nibras.app.user.entity.User;
import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Controller behaviour that does not need a database: rate limits, validation, delegation, and the path contract the clients rely on. */
class SearchControllerTest {

    final SearchService search = mock(SearchService.class);
    final SearchRateLimiter limiter = mock(SearchRateLimiter.class);
    final FeedbackService feedback = mock(FeedbackService.class);
    final QueryLogService logs = mock(QueryLogService.class);
    final SearchProperties props = new SearchProperties();
    final SearchController c = new SearchController(search, mock(SuggestionService.class), mock(TrendingService.class), logs, feedback, limiter, props);
    final HttpServletRequest http = mock(HttpServletRequest.class);

    @Test void searchIsRateLimitedPerUser() {
        when(limiter.allow(eq("search"), any(), anyInt())).thenReturn(false);
        AppException e = assertThrows(AppException.class, () -> c.searchV2("olive", null, null, null, null, null, null, false, null, http));
        assertEquals(HttpStatus.TOO_MANY_REQUESTS, e.getStatus());
        verifyNoInteractions(search);
    }

    @Test void bothPathsDelegateToTheSameService() {
        when(limiter.allow(anyString(), any(), anyInt())).thenReturn(true);
        SearchResponse r = mock(SearchResponse.class);
        when(search.search(any(), any())).thenReturn(r);
        assertSame(r, c.searchV2("olive", "reels", "7d", "ar", "newest", null, 10, true, null, http));
        assertSame(r, c.searchOnLegacyPath("olive", null, null, null, null, null, null, false, null, http));
        verify(search, times(2)).search(any(), any());
    }

    @Test void feedbackNeedsEventsAndIsRateLimited() {
        when(limiter.allow(anyString(), any(), anyInt())).thenReturn(true);
        assertThrows(AppException.class, () -> c.feedback(null, new FeedbackBatch(List.of()), http));
        when(feedback.ingest(any())).thenReturn(2);
        assertEquals(Map.of("accepted", 2), c.feedback(null, new FeedbackBatch(List.of(new FeedbackEvent("1", "POST", UUID.randomUUID(), 0, "CLICK", null))), http));
        when(limiter.allow(eq("feedback"), any(), anyInt())).thenReturn(false);
        assertThrows(AppException.class, () -> c.feedback(null, new FeedbackBatch(List.of(new FeedbackEvent("1", "POST", UUID.randomUUID(), 0, "CLICK", null))), http));
    }

    @Test void thePathContractClientsDependOn() throws Exception {
        assertEquals("/api/v1/search", SearchController.class.getAnnotation(RequestMapping.class).value()[0]);
        GetMapping legacyPath = SearchController.class.getMethod("searchOnLegacyPath", String.class, String.class, String.class, String.class, String.class, String.class, Integer.class, boolean.class, User.class, HttpServletRequest.class).getAnnotation(GetMapping.class);
        assertArrayEquals(new String[]{"v=2"}, legacyPath.params(), "the new engine answers the legacy path only when v=2 is given, so the legacy clients are untouched");
        GetMapping v2 = SearchController.class.getMethod("searchV2", String.class, String.class, String.class, String.class, String.class, String.class, Integer.class, boolean.class, User.class, HttpServletRequest.class).getAnnotation(GetMapping.class);
        assertArrayEquals(new String[]{"/v2"}, v2.value());
        GetMapping tagContent = TagPageController.class.getMethod("content", String.class, String.class, String.class, String.class, int.class, User.class).getAnnotation(GetMapping.class);
        assertArrayEquals(new String[]{"v=2"}, tagContent.params());
        assertArrayEquals(new String[]{"/{key}/content"}, tagContent.value());
    }
}
