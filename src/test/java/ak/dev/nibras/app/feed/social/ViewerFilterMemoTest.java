package ak.dev.nibras.app.feed.social;

import ak.dev.nibras.app.feed.store.FeedPreferenceStore;
import ak.dev.nibras.app.feed.store.ProfileLookup;
import ak.dev.nibras.app.user.repository.UserBlockRepository;
import ak.dev.nibras.app.settings.privacy.service.MuteService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** The per-request viewer filter is built once per request and NEVER carried to the next one. */
class ViewerFilterMemoTest {

    final UserBlockRepository blocks = mock(UserBlockRepository.class);
    final MuteService mutes = mock(MuteService.class);
    final FeedPreferenceStore prefs = mock(FeedPreferenceStore.class);
    final EligibilityService svc = new EligibilityService(blocks, mutes, prefs, mock(ProfileLookup.class));
    final UUID viewer = UUID.randomUUID();

    @AfterEach void clear() { RequestContextHolder.resetRequestAttributes(); }

    @Test
    void builtOncePerRequestButFreshForTheNextOne() {
        when(blocks.findAllRelatedBlockedIds(viewer)).thenReturn(List.of());
        when(mutes.mutedIds(viewer)).thenReturn(java.util.Set.of());
        when(prefs.activeFeedback(eq(viewer), anyInt())).thenReturn(List.of());

        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(new MockHttpServletRequest()));
        var a = svc.filterForRequest(viewer);
        var b = svc.filterForRequest(viewer);
        assertSame(a, b);
        verify(blocks, times(1)).findAllRelatedBlockedIds(viewer);

        // a new request sees a block made in between
        UUID blocked = UUID.randomUUID();
        when(blocks.findAllRelatedBlockedIds(viewer)).thenReturn(List.of(blocked));
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(new MockHttpServletRequest()));
        assertTrue(svc.filterForRequest(viewer).blocked().contains(blocked));
    }

    @Test
    void outsideARequestItJustBuilds() {
        when(blocks.findAllRelatedBlockedIds(viewer)).thenReturn(List.of());
        when(mutes.mutedIds(viewer)).thenReturn(java.util.Set.of());
        when(prefs.activeFeedback(eq(viewer), anyInt())).thenReturn(List.of());
        svc.filterForRequest(viewer);
        svc.filterForRequest(viewer);
        verify(blocks, times(2)).findAllRelatedBlockedIds(viewer);
    }
}
