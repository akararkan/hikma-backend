package ak.dev.nibras.app.activity.v2;

import ak.dev.nibras.app.activity.cassandra.entity.ReelViewEntity;
import ak.dev.nibras.app.activity.cassandra.repository.ReelViewCassandraRepository;
import ak.dev.nibras.app.activity.dto.ReelViewResponse;
import ak.dev.nibras.app.activity.mapper.ReelViewMapper;
import ak.dev.nibras.app.activity.service.UserActivityService;
import ak.dev.nibras.app.activity.service.impl.ReelViewServiceImpl;
import ak.dev.nibras.app.common.exception.AppException;
import ak.dev.nibras.app.post.cassandra.service.AuthorAffinityService;
import ak.dev.nibras.app.post.cassandra.service.CassandraViewService;
import ak.dev.nibras.app.post.dto.AuthorSummary;
import ak.dev.nibras.app.post.dto.FeedItemResponse;
import ak.dev.nibras.app.post.dto.PostMediaDto;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Watch history by cursor (GET /users/me/reels/watched/page): the date range and the cursor become one clustering
 * range, a reel the viewer may no longer see is sent as an id only, and a video address is sent only when approved.
 */
class ReelWatchHistoryPageTest {

    final UUID me = UUID.randomUUID();
    final ReelViewCassandraRepository repo = mock(ReelViewCassandraRepository.class);
    final ActivityContentResolver resolver = mock(ActivityContentResolver.class);

    private ReelViewServiceImpl service() {
        ReelViewServiceImpl s = new ReelViewServiceImpl(repo, new ReelViewMapper(), mock(UserActivityService.class),
                mock(CassandraViewService.class), mock(AuthorAffinityService.class));
        s.setContentResolver(resolver);
        return s;
    }

    private ReelViewEntity row(Instant at) {
        return ReelViewEntity.builder().userId(me).createdAt(at).reelViewId(UUID.randomUUID())
                .postId(UUID.randomUUID()).watchedSeconds(7).build();
    }

    private List<ReelViewEntity> rows(int n, Instant newest) {
        List<ReelViewEntity> out = new ArrayList<>();
        for (int i = 0; i < n; i++) out.add(row(newest.minusSeconds(i * 60L)));
        return out;
    }

    @Test void aFullPageCarriesACursorAtItsLastRowAndTheNextPageStartsBelowIt() {
        Instant newest = Instant.parse("2026-12-29T10:00:00Z");
        List<ReelViewEntity> all = rows(3, newest);
        when(repo.range(eq(me), any(), any(), eq(3))).thenReturn(all);

        ReelViewResponse.CursorPage page = service().pageMyWatched(me, null, null, null, 2);

        assertEquals(2, page.items().size());
        assertEquals(String.valueOf(all.get(1).getCreatedAt().toEpochMilli()), page.nextCursor());

        when(repo.range(eq(me), any(), any(), eq(3))).thenReturn(all.subList(2, 3));
        ReelViewResponse.CursorPage last = service().pageMyWatched(me, null, null, page.nextCursor(), 2);
        ArgumentCaptor<Instant> before = ArgumentCaptor.forClass(Instant.class);
        verify(repo, times(2)).range(eq(me), any(), before.capture(), eq(3));
        assertEquals(all.get(1).getCreatedAt(), before.getValue());
        assertEquals(1, last.items().size());
        assertNull(last.nextCursor());
    }

    @Test void theDateRangeIsPassedAsTheClusteringRange() {
        Instant since = Instant.parse("2026-12-28T00:00:00Z"), until = Instant.parse("2026-12-29T00:00:00Z");
        when(repo.range(any(), any(), any(), anyInt())).thenReturn(List.of());
        service().pageMyWatched(me, since, until, null, 20);
        verify(repo).range(me, since, until, 21);
    }

    @Test void aCursorOlderThanUntilWinsAndANewerOneDoesNot() {
        Instant since = Instant.parse("2026-12-28T00:00:00Z"), until = Instant.parse("2026-12-29T00:00:00Z");
        Instant inside = Instant.parse("2026-12-28T12:00:00Z");
        when(repo.range(any(), any(), any(), anyInt())).thenReturn(List.of());
        service().pageMyWatched(me, since, until, String.valueOf(inside.toEpochMilli()), 20);
        verify(repo).range(me, since, inside, 21);
        service().pageMyWatched(me, since, until, String.valueOf(until.plusSeconds(60).toEpochMilli()), 20);
        verify(repo).range(me, since, until, 21);
    }

    @Test void anEmptyRangeReadsNothing() {
        Instant t = Instant.parse("2026-12-28T00:00:00Z");
        ReelViewResponse.CursorPage page = service().pageMyWatched(me, t, t, null, 20);
        assertTrue(page.items().isEmpty());
        assertNull(page.nextCursor());
        verifyNoInteractions(repo);
    }

    @Test void theLimitIsClamped() {
        when(repo.range(any(), any(), any(), anyInt())).thenReturn(List.of());
        service().pageMyWatched(me, null, null, null, 5000);
        verify(repo).range(eq(me), any(), any(), eq(51));
        service().pageMyWatched(me, null, null, null, 0);
        verify(repo).range(eq(me), any(), any(), eq(2));
    }

    @Test void aBadCursorIsA400() {
        AppException e = assertThrows(AppException.class, () -> service().pageMyWatched(me, null, null, "abc", 20));
        assertEquals(400, e.getStatus().value());
        verifyNoInteractions(repo);
    }

    @Test void aReelTheViewerMayNoLongerSeeIsAnIdOnly() {
        List<ReelViewEntity> two = rows(2, Instant.parse("2026-12-29T10:00:00Z"));
        UUID seen = two.get(0).getPostId(), gone = two.get(1).getPostId();
        when(repo.range(any(), any(), any(), anyInt())).thenReturn(two);
        when(resolver.reelSummaries(eq(me), any())).thenReturn(Map.of(seen,
                ReelViewResponse.ReelSummary.builder().id(seen).textPreview("caption").thumbnailUrl("still").build()));

        List<ReelViewResponse> items = service().pageMyWatched(me, null, null, null, 20).items();

        assertEquals(Boolean.TRUE, items.get(0).getAvailable());
        assertEquals("still", items.get(0).getReel().getThumbnailUrl());
        assertEquals(Boolean.FALSE, items.get(1).getAvailable());
        assertEquals(gone, items.get(1).getReel().getId());
        assertNull(items.get(1).getReel().getTextPreview());
        assertNull(items.get(1).getReel().getMediaUrl());
        assertNull(items.get(1).getReel().getAuthor());
    }

    @Test void aFailedSummaryLookupLeavesIdsOnly() {
        when(repo.range(any(), any(), any(), anyInt())).thenReturn(rows(2, Instant.parse("2026-12-29T10:00:00Z")));
        when(resolver.reelSummaries(any(), any())).thenThrow(new IllegalStateException("down"));
        List<ReelViewResponse> items = service().pageMyWatched(me, null, null, null, 20).items();
        assertEquals(2, items.size());
        assertEquals(Boolean.FALSE, items.get(0).getAvailable());
    }

    @Test void theOldListAlsoCarriesSummaries() {
        List<ReelViewEntity> one = rows(1, Instant.parse("2026-12-29T10:00:00Z"));
        UUID id = one.get(0).getPostId();
        when(repo.firstPage(me, 20)).thenReturn(one);
        when(resolver.reelSummaries(eq(me), any())).thenReturn(Map.of(id,
                ReelViewResponse.ReelSummary.builder().id(id).textPreview("caption").build()));
        var page = service().listMyWatched(me, org.springframework.data.domain.PageRequest.of(0, 20));
        assertEquals("caption", page.getContent().get(0).getReel().getTextPreview());
    }

    // ── the summary itself ───────────────────────────────────────────────

    private static PostMediaDto media(String url, String type, String thumb, String poster, String status) {
        return new PostMediaDto(url, type, thumb, null, Map.of(), false, 1080, 1920, 14, null, null, null, 0.5625,
                null, null, null, 14_000L, poster, status);
    }

    private static FeedItemResponse reel(List<PostMediaDto> media) {
        UUID author = UUID.randomUUID();
        return new FeedItemResponse(UUID.randomUUID(), author, new AuthorSummary(author, "demo_user", "Demo User", "avatar"),
                "POST", "REEL", "  a caption  ", "cover", "video", 0, 0, 0, 0, 0, false, false, Instant.now(),
                null, null, null, null, media, null, null, null);
    }

    @Test void anApprovedVideoCarriesItsStillAndAddress() {
        var s = ActivityContentResolver.toReelSummary(reel(List.of(media("v.mp4", "VIDEO", null, "poster.jpg", "approved"))));
        assertEquals("a caption", s.getTextPreview());
        assertEquals("poster.jpg", s.getThumbnailUrl());
        assertEquals("v.mp4", s.getMediaUrl());
        assertEquals(14, s.getDurationSeconds());
        assertEquals("demo_user", s.getAuthor().getUsername());
        assertEquals("avatar", s.getAuthor().getAvatarUrl());
    }

    @Test void aVideoNotClearedByModerationCarriesNoAddressAndNoStill() {
        for (String status : new String[] { "pending", "rejected", null }) {
            var s = ActivityContentResolver.toReelSummary(reel(List.of(media("v.mp4", "VIDEO", "t.jpg", "poster.jpg", status))));
            assertNull(s.getMediaUrl(), String.valueOf(status));
            assertNull(s.getThumbnailUrl(), String.valueOf(status));
        }
        var hidden = ActivityContentResolver.toReelSummary(reel(List.of(media(null, "VIDEO", "t.jpg", "poster.jpg", "approved"))));
        assertNull(hidden.getMediaUrl());
        assertNull(hidden.getThumbnailUrl());
    }

    @Test void aReelWithNoMediaListStillHasCaptionAndAuthor() {
        var s = ActivityContentResolver.toReelSummary(reel(null));
        assertEquals("a caption", s.getTextPreview());
        assertNull(s.getMediaUrl());
        assertNotNull(s.getAuthor());
    }
}
