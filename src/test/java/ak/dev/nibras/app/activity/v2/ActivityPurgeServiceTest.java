package ak.dev.nibras.app.activity.v2;

import ak.dev.nibras.app.activity.cassandra.entity.ReelViewEntity;
import ak.dev.nibras.app.activity.cassandra.entity.UserActivityByTypeEntity;
import ak.dev.nibras.app.activity.cassandra.repository.ActivityLookupRepository;
import ak.dev.nibras.app.activity.cassandra.repository.ReelViewCassandraRepository;
import ak.dev.nibras.app.activity.cassandra.repository.UserActivityByTypeRepository;
import ak.dev.nibras.app.activity.cassandra.repository.UserActivityCassandraRepository;
import ak.dev.nibras.app.activity.v2.cassandra.*;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.*;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Auto-delete: one instance (lock), only users with a setting, batches of 1,000, history only. */
class ActivityPurgeServiceTest {

    final Instant now = Instant.parse("2026-12-26T04:20:00Z");
    final ActivitySettingsStore store = mock(ActivitySettingsStore.class);
    final ActivityViewByUserRepository times = mock(ActivityViewByUserRepository.class);
    final ActivityViewStateRepository states = mock(ActivityViewStateRepository.class);
    final ActivityTypePageRepository typePages = mock(ActivityTypePageRepository.class);
    final UserActivityCassandraRepository rows = mock(UserActivityCassandraRepository.class);
    final UserActivityByTypeRepository byType = mock(UserActivityByTypeRepository.class);
    final ActivityLookupRepository lookups = mock(ActivityLookupRepository.class);
    final ActivityReelPingRepository pings = mock(ActivityReelPingRepository.class);
    final ReelViewCassandraRepository reelViews = mock(ReelViewCassandraRepository.class);
    final ActivityRedisState redis = mock(ActivityRedisState.class);
    final ActivityPurgeService svc = new ActivityPurgeService(store, mock(ActivitySettingsService.class), times, states,
            typePages, rows, byType, lookups, pings, reelViews, redis);

    @BeforeEach void wire() {
        svc.clock = Clock.fixed(now, ZoneOffset.UTC);
        when(redis.tryLock(eq(ActivityPurgeService.LOCK), any())).thenReturn("token");
        when(times.olderThan(any(), any(), anyInt())).thenReturn(List.of());
        when(typePages.olderThan(any(), any(), any(), anyInt())).thenReturn(List.of());
        when(pings.olderThan(any(), any(), anyInt())).thenReturn(List.of());
    }

    @Test void onlyUsersWithASettingAreTouchedEachWithTheirOwnCutoff() {
        UUID a = UUID.randomUUID(), b = UUID.randomUUID();
        when(store.autoDeletePage(isNull(), eq(1_000))).thenReturn(List.of(
                new ActivitySettingsStore.AutoDelete(a, 30), new ActivitySettingsStore.AutoDelete(b, 365)));
        svc.runOnce();
        verify(times).olderThan(a, now.minus(Duration.ofDays(30)), 1_000);
        verify(times).olderThan(b, now.minus(Duration.ofDays(365)), 1_000);
        verify(times, times(2)).olderThan(any(), any(), anyInt());             // nobody else
        verify(redis).unlock(ActivityPurgeService.LOCK, "token");
    }

    @Test void deletesInBatchesOf1000UntilNothingOlderIsLeft() {
        UUID u = UUID.randomUUID();
        Instant cutoff = now.minus(Duration.ofDays(90));
        when(store.autoDeletePage(isNull(), eq(1_000))).thenReturn(List.of(new ActivitySettingsStore.AutoDelete(u, 90)));
        when(times.olderThan(u, cutoff, 1_000)).thenReturn(viewRows(u, 1_000), viewRows(u, 1_000), viewRows(u, 7));
        when(states.find(eq(u), any(), any())).thenReturn(Optional.empty());
        when(typePages.olderThan(u, "GLOBAL_SEARCH", cutoff, 1_000)).thenReturn(searchRows(u, 1_000), searchRows(u, 3));
        List<ReelViewEntity> pingsPage = List.of(new ReelViewEntity(u, cutoff.minusSeconds(1), UUID.randomUUID(), UUID.randomUUID(), 4));
        when(pings.olderThan(u, cutoff, 1_000)).thenReturn(pingsPage);

        assertEquals(2_007 + 1_003 + 1, svc.runOnce());
        verify(times, times(3)).olderThan(u, cutoff, 1_000);
        verify(times, times(2_007)).deleteRow(eq(u), any(), any(), any());
        verify(rows, times(1_003)).delete(eq(u), any(), any());
        verify(byType, times(1_003)).delete(eq(u), eq("GLOBAL_SEARCH"), any(), any());
        verify(lookups, times(1_003)).deleteById(any());
        verify(reelViews).delete(eq(u), any(), any());
        verify(redis).evictCounts(u);
    }

    @Test void onlyHistoryTypesArePurgedNeverLikesCommentsOrSaves() {
        UUID u = UUID.randomUUID();
        svc.purgeOlderThan(u, now);
        org.mockito.ArgumentCaptor<String> types = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(typePages, times(5)).olderThan(eq(u), types.capture(), any(), anyInt());
        assertEquals(List.of("REEL_WATCH", "STORY_VIEWED", "PROFILE_VIEW", "GLOBAL_SEARCH", "HASHTAG_SEARCH"),
                types.getAllValues());
    }

    @Test void aSecondInstanceDoesNotRun() {
        when(redis.tryLock(eq(ActivityPurgeService.LOCK), any())).thenReturn(null);
        assertEquals(-1, svc.runOnce());
        verifyNoInteractions(store, times, typePages, rows);
    }

    @Test void stateRowGoesOnlyWhenItStillPointsAtThePurgedRow() {
        UUID u = UUID.randomUUID(), stale = UUID.randomUUID(), current = UUID.randomUUID();
        Instant old = now.minus(Duration.ofDays(100));
        when(times.olderThan(eq(u), any(), anyInt())).thenReturn(List.of(
                ActivityViewByUserEntity.builder().userId(u).lastViewedAt(old).contentType("reel").contentId(stale).build(),
                ActivityViewByUserEntity.builder().userId(u).lastViewedAt(old).contentType("reel").contentId(current).build()));
        when(states.find(u, "reel", stale)).thenReturn(Optional.of(ActivityViewStateEntity.builder().lastViewedAt(old).build()));
        when(states.find(u, "reel", current)).thenReturn(Optional.of(ActivityViewStateEntity.builder().lastViewedAt(now).build()));
        svc.purgeOlderThan(u, now.minus(Duration.ofDays(30)));
        verify(states).deleteRow(u, "reel", stale);
        verify(states, never()).deleteRow(u, "reel", current);           // viewed again since: keep
    }

    @Test void accountDeletionDropsBothViewPartitionsAndTheSettingsRow() {
        UUID u = UUID.randomUUID();
        svc.purgeAccount(u);
        verify(times).deletePartition(u);
        verify(states).deletePartition(u);
        verify(store).delete(u);
    }

    private static List<ActivityViewByUserEntity> viewRows(UUID u, int n) {
        List<ActivityViewByUserEntity> out = new ArrayList<>(n);
        for (int i = 0; i < n; i++) out.add(ActivityViewByUserEntity.builder().userId(u)
                .lastViewedAt(Instant.parse("2026-01-01T00:00:00Z").plusMillis(i)).contentType("post")
                .contentId(UUID.randomUUID()).build());
        return out;
    }

    private static List<UserActivityByTypeEntity> searchRows(UUID u, int n) {
        List<UserActivityByTypeEntity> out = new ArrayList<>(n);
        for (int i = 0; i < n; i++) out.add(UserActivityByTypeEntity.builder().userId(u).activityType("GLOBAL_SEARCH")
                .createdAt(Instant.parse("2026-01-01T00:00:00Z").plusMillis(i)).activityId(UUID.randomUUID()).build());
        return out;
    }
}
