package ak.dev.nibras.app.activity.v2;

import ak.dev.nibras.app.activity.v2.cassandra.*;
import ak.dev.nibras.app.common.exception.AppException;
import ak.dev.nibras.app.post.cassandra.entity.PostByIdEntity;
import ak.dev.nibras.app.post.cassandra.repository.PostByIdRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.*;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class ActivityViewRecorderTest {

    final UUID me = UUID.randomUUID(), author = UUID.randomUUID();
    final Instant now = Instant.parse("2026-12-26T09:00:00Z");
    final ActivityViewByUserRepository times = mock(ActivityViewByUserRepository.class);
    final ActivityViewStateRepository states = mock(ActivityViewStateRepository.class);
    final ActivitySettingsService settings = mock(ActivitySettingsService.class);
    final ActivityRedisState redis = mock(ActivityRedisState.class);
    final ActivityContentResolver resolver = mock(ActivityContentResolver.class);
    final PostByIdRepository posts = mock(PostByIdRepository.class);
    final ActivityViewRecorder rec = new ActivityViewRecorder(times, states, settings, redis, resolver, posts);

    /** In-memory tables behind the two repositories. */
    final Map<String, ActivityViewStateEntity> stateTable = new HashMap<>();
    final Map<String, ActivityViewByUserEntity> timeTable = new HashMap<>();
    final Set<String> claimed = new HashSet<>();

    static String k(Object type, Object id) { return type + "|" + id; }
    static String tk(Object at, Object type, Object id) { return at + "|" + type + "|" + id; }

    @BeforeEach void wire() {
        rec.clock = Clock.fixed(now, ZoneOffset.UTC);
        when(states.find(any(), any(), any())).thenAnswer(i -> Optional.ofNullable(stateTable.get(k(i.getArgument(1), i.getArgument(2)))));
        when(states.save(any())).thenAnswer(i -> {
            ActivityViewStateEntity s = i.getArgument(0);
            stateTable.put(k(s.getContentType(), s.getContentId()), s);
            return s;
        });
        when(times.save(any())).thenAnswer(i -> {
            ActivityViewByUserEntity t = i.getArgument(0);
            timeTable.put(tk(t.getLastViewedAt(), t.getContentType(), t.getContentId()), t);
            return t;
        });
        doAnswer(i -> timeTable.remove(tk(i.getArgument(1), i.getArgument(2), i.getArgument(3))))
                .when(times).deleteRow(any(), any(), any(), any());
        when(redis.claimEvent(any(), any())).thenAnswer(i -> claimed.add(i.getArgument(0) + ":" + i.getArgument(1)));
    }

    private ActivityViewStateEntity state(String type, UUID id) { return stateTable.get(k(type, id)); }

    // ── upsert rules ─────────────────────────────────────────────────────

    @Test void firstViewCreatesOneRowWithCountOne() {
        UUID reel = UUID.randomUUID();
        rec.upsert(me, "reel", reel, 4_000, 15_000L, false, now);
        ActivityViewStateEntity s = state("reel", reel);
        assertEquals(1, s.getViewCount());
        assertEquals(4_000L, s.getWatchMs());
        assertEquals(now, s.getLastViewedAt());
        assertEquals(now, s.getFirstViewedAt());
        assertEquals(Set.of(tk(now, "reel", reel)), timeTable.keySet());
    }

    @Test void repeatWithin30MinutesAddsWatchTimeNotACountAndMovesTheRow() {
        UUID reel = UUID.randomUUID();
        rec.upsert(me, "reel", reel, 4_000, null, false, now);
        Instant again = now.plus(Duration.ofMinutes(29));
        rec.upsert(me, "reel", reel, 5_000, null, true, again);
        ActivityViewStateEntity s = state("reel", reel);
        assertEquals(1, s.getViewCount());
        assertEquals(9_000L, s.getWatchMs());
        assertTrue(s.getCompleted());
        assertEquals(again, s.getLastViewedAt());
        assertEquals(Set.of(tk(again, "reel", reel)), timeTable.keySet(), "one row, at the new time");
    }

    @Test void viewAfter30MinutesIsANewView() {
        UUID reel = UUID.randomUUID();
        rec.upsert(me, "reel", reel, 1_000, null, false, now);
        rec.upsert(me, "reel", reel, 1_000, null, false, now.plus(Duration.ofMinutes(30)));
        rec.upsert(me, "reel", reel, 1_000, null, false, now.plus(Duration.ofMinutes(45)));
        assertEquals(2, state("reel", reel).getViewCount());
        assertEquals(3_000L, state("reel", reel).getWatchMs());
        assertEquals(1, timeTable.size());
    }

    @Test void anOlderLateEventNeverMovesLastViewedAtBack() {
        UUID post = UUID.randomUUID();
        rec.upsert(me, "post", post, 2_000, null, false, now);
        Instant late = now.minus(Duration.ofHours(2));
        rec.upsert(me, "post", post, 3_000, null, false, late);
        ActivityViewStateEntity s = state("post", post);
        assertEquals(now, s.getLastViewedAt());
        assertEquals(late, s.getFirstViewedAt());
        assertEquals(1, s.getViewCount());
        assertEquals(5_000L, s.getWatchMs());
        assertEquals(Set.of(tk(now, "post", post)), timeTable.keySet());
        assertEquals(5_000L, timeTable.values().iterator().next().getWatchMs(), "the time row mirrors the totals");
    }

    // ── POST /events ─────────────────────────────────────────────────────

    private ActivityDtos.Event ev(UUID eventId, UUID content, String type, long watch, String at) {
        return new ActivityDtos.Event(eventId.toString(), type, content.toString(), watch, null, false, at);
    }

    private void visible(UUID id, UUID by, String postType) {
        PostByIdEntity p = ActivityQueryServiceTest.post(id, postType, "PUBLISHED");
        p.setAuthorId(by);
        when(resolver.resolve(eq(me), anyCollection())).thenAnswer(i -> {
            Map<UUID, ActivityContentResolver.Resolved> m = new HashMap<>();
            for (Object o : (Collection<?>) i.getArgument(1)) {
                if (o.equals(id)) m.put(id, new ActivityContentResolver.Resolved(p, new ActivityDtos.Content(id.toString(),
                        ActivityContentResolver.kindOf(postType), null, null, null, null,
                        new ActivityDtos.Author(by.toString(), "n", "u", false, null))));
            }
            return m;
        });
    }

    @Test void theSameEventIdIsCountedOnceAcrossRetriesAndInsideABatch() {
        UUID post = UUID.randomUUID(), e1 = UUID.randomUUID(), e2 = UUID.randomUUID();
        visible(post, author, "POST");
        List<ActivityDtos.Event> batch = List.of(ev(e1, post, "post", 2_400, null), ev(e1, post, "post", 2_400, null),
                ev(e2, post, "post", 1_000, null));
        assertEquals(2, rec.recordEvents(me, batch));
        assertEquals(0, rec.recordEvents(me, batch), "a retried batch adds nothing");
        assertEquals(3_400L, state("post", post).getWatchMs());
    }

    @Test void eventTimesAreClampedTo5MinutesAheadAnd24HoursOld() {
        assertEquals(now.plus(Duration.ofMinutes(5)), ActivityViewRecorder.clampAt(now.plus(Duration.ofHours(3)), now));
        assertEquals(now.minus(Duration.ofHours(24)), ActivityViewRecorder.clampAt(now.minus(Duration.ofDays(9)), now));
        assertEquals(now.minusSeconds(2), ActivityViewRecorder.clampAt(now.minusSeconds(2), now));
        assertEquals(now, ActivityViewRecorder.clampAt(null, now));

        UUID future = UUID.randomUUID();
        visible(future, author, "REEL");
        rec.recordEvents(me, List.of(ev(UUID.randomUUID(), future, "reel", 1, "2027-06-01T00:00:00Z")));
        assertEquals(now.plus(Duration.ofMinutes(5)), state("reel", future).getLastViewedAt());

        UUID old = UUID.randomUUID();
        visible(old, author, "POST");
        rec.recordEvents(me, List.of(ev(UUID.randomUUID(), old, "post", 1, "2020-01-01T00:00:00Z")));
        assertEquals(now.minus(Duration.ofHours(24)), state("post", old).getLastViewedAt());
    }

    @Test void ownContentAndUnavailableContentAreNotRecorded() {
        UUID mine = UUID.randomUUID();
        visible(mine, me, "REEL");
        assertEquals(0, rec.recordEvents(me, List.of(ev(UUID.randomUUID(), mine, "reel", 9_000, null))));
        UUID hidden = UUID.randomUUID();
        when(resolver.resolve(eq(me), anyCollection())).thenReturn(Map.of(hidden, new ActivityContentResolver.Resolved(null, null)));
        assertEquals(0, rec.recordEvents(me, List.of(ev(UUID.randomUUID(), hidden, "post", 9_000, null))));
        assertTrue(stateTable.isEmpty());
        assertTrue(claimed.isEmpty(), "nothing claimed for an event that is not stored");
    }

    @Test void theStoredPostTypeDecidesTheCategory() {
        UUID reel = UUID.randomUUID();
        visible(reel, author, "REEL");
        rec.recordEvents(me, List.of(ev(UUID.randomUUID(), reel, "post", 1_000, null)));
        assertNotNull(state("reel", reel));
        assertNull(state("post", reel));
    }

    @Test void pausedAcceptsAndStoresNothing() {
        when(settings.isHistoryPaused(me)).thenReturn(true);
        assertEquals(0, rec.recordEvents(me, List.of(ev(UUID.randomUUID(), UUID.randomUUID(), "post", 1, null))));
        verifyNoInteractions(resolver, times, states);
        verify(redis, never()).claimEvent(any(), any());
    }

    @Test void invalidEventsAreDroppedAndMoreThan50IsRejected() {
        assertEquals(0, rec.recordEvents(me, List.of(new ActivityDtos.Event("nope", "post", UUID.randomUUID().toString(), 1L, null, false, null),
                new ActivityDtos.Event(UUID.randomUUID().toString(), "story", UUID.randomUUID().toString(), 1L, null, false, null))));
        verifyNoInteractions(resolver);
        List<ActivityDtos.Event> many = new ArrayList<>();
        for (int i = 0; i < 51; i++) many.add(ev(UUID.randomUUID(), UUID.randomUUID(), "post", 1, null));
        assertEquals("INVALID_RANGE", assertThrows(AppException.class, () -> rec.recordEvents(me, many)).getErrorCode());
    }

    @Test void aFailedWriteReleasesTheEventIdForTheRetry() {
        UUID post = UUID.randomUUID(), e = UUID.randomUUID();
        visible(post, author, "POST");
        doThrow(new IllegalStateException("cassandra down")).when(times).save(any());
        assertEquals(0, rec.recordEvents(me, List.of(ev(e, post, "post", 1, null))));
        verify(redis).releaseEvent(me, e);
    }

    // ── Reels viewer tee ─────────────────────────────────────────────────

    @Test void reelWatchTeeRecordsOthersReelsInMillisecondsSkipsOwnAndPaused() {
        UUID theirs = UUID.randomUUID(), mine = UUID.randomUUID();
        PostByIdEntity t = ActivityQueryServiceTest.post(theirs, "REEL", "PUBLISHED");
        t.setAuthorId(author);
        PostByIdEntity m = ActivityQueryServiceTest.post(mine, "REEL", "PUBLISHED");
        m.setAuthorId(me);
        when(posts.findById(theirs)).thenReturn(Optional.of(t));
        when(posts.findById(mine)).thenReturn(Optional.of(m));

        rec.recordReelWatch(me, theirs, 12);
        rec.recordReelWatch(me, mine, 12);
        assertEquals(12_000L, state("reel", theirs).getWatchMs());
        assertNull(state("reel", mine));

        when(settings.isHistoryPaused(me)).thenReturn(true);
        rec.recordReelWatch(me, theirs, 5);
        assertEquals(12_000L, state("reel", theirs).getWatchMs());
    }
}
