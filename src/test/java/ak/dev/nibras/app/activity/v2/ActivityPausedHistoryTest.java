package ak.dev.nibras.app.activity.v2;

import ak.dev.nibras.app.activity.cassandra.repository.ActivityLookupRepository;
import ak.dev.nibras.app.activity.cassandra.repository.ReelViewCassandraRepository;
import ak.dev.nibras.app.activity.cassandra.repository.UserActivityByTypeRepository;
import ak.dev.nibras.app.activity.cassandra.repository.UserActivityCassandraRepository;
import ak.dev.nibras.app.activity.mapper.ReelViewMapper;
import ak.dev.nibras.app.activity.mapper.UserActivityMapper;
import ak.dev.nibras.app.activity.realtime.UserActivityRealtimeBroadcaster;
import ak.dev.nibras.app.activity.service.UserActivityService;
import ak.dev.nibras.app.activity.service.impl.ReelViewServiceImpl;
import ak.dev.nibras.app.activity.service.impl.UserActivityServiceImpl;
import ak.dev.nibras.app.admin.analytics.FunnelTracker;
import ak.dev.nibras.app.admin.analytics.MetricDailyService;
import ak.dev.nibras.app.post.cassandra.service.AuthorAffinityService;
import ak.dev.nibras.app.post.cassandra.service.CassandraViewService;
import ak.dev.nibras.app.post.enums.PostReactionType;
import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Pause (docs/activity/ACTIVITY_API.md): no view rows and no REEL_WATCH / search / story-view / profile-view log rows;
 * the public view counter, the affinity signal, likes, comments and saves are never touched.
 */
class ActivityPausedHistoryTest {

    final UUID me = UUID.randomUUID(), post = UUID.randomUUID();
    final ActivitySettingsService settings = mock(ActivitySettingsService.class);

    // ── the Reels viewer call ────────────────────────────────────────────

    final ReelViewCassandraRepository reelRepo = mock(ReelViewCassandraRepository.class);
    final UserActivityService log = mock(UserActivityService.class);
    final CassandraViewService views = mock(CassandraViewService.class);
    final AuthorAffinityService affinity = mock(AuthorAffinityService.class);
    final ActivityViewRecorder recorder = mock(ActivityViewRecorder.class);

    private ReelViewServiceImpl reels() {
        ReelViewServiceImpl s = new ReelViewServiceImpl(reelRepo, mock(ReelViewMapper.class), log, views, affinity);
        s.setHistorySettings(settings);
        s.setViewRecorder(recorder);
        return s;
    }

    @Test void pausedReelWatchWritesNoHistoryButStillCountsTheView() {
        when(settings.isHistoryPaused(me)).thenReturn(true);
        reels().recordWatch(me, post, 12);
        verify(reelRepo, never()).save(any());
        verify(recorder, never()).recordReelWatch(any(), any(), any());
        verify(views).recordView(post, me);                                         // public counter
        verify(affinity).recordForPost(me, post, AuthorAffinityService.WEIGHT_WATCH);  // feed signal
        verify(log).recordReelWatch(me, post, 12);                                   // gated inside the log (below)
    }

    @Test void unpausedReelWatchIsTeedIntoTheViewTable() {
        when(settings.isHistoryPaused(me)).thenReturn(false);
        reels().recordWatch(me, post, 12);
        verify(reelRepo).save(any());
        verify(recorder).recordReelWatch(me, post, 12);
        verify(views).recordView(post, me);
    }

    // ── the activity log's write primitive ───────────────────────────────

    final UserActivityCassandraRepository rows = mock(UserActivityCassandraRepository.class);
    final UserActivityByTypeRepository byType = mock(UserActivityByTypeRepository.class);
    final ActivityLookupRepository lookup = mock(ActivityLookupRepository.class);
    final MetricDailyService metrics = mock(MetricDailyService.class);

    private UserActivityServiceImpl activityLog() {
        UserActivityServiceImpl s = new UserActivityServiceImpl(rows, byType, lookup, mock(UserActivityMapper.class),
                mock(UserActivityRealtimeBroadcaster.class), metrics, mock(FunnelTracker.class));
        s.setHistorySettings(settings);
        return s;
    }

    @Test void pausedSkipsViewAndSearchRowsOnly() {
        when(settings.isHistoryPaused(me)).thenReturn(true);
        UserActivityServiceImpl s = activityLog();
        s.recordReelWatch(me, post, 12);
        s.recordGlobalSearch(me, "olive", "ALL", 3);
        s.recordHashtagSearch(me, "gaza", 3);
        s.recordProfileView(me, UUID.randomUUID());
        verify(rows, never()).save(any());
        verify(byType, never()).save(any());
        verify(lookup, never()).save(any());
        verify(metrics).bump("activity.REEL_WATCH");                    // population counters hold no history

        s.recordPostReaction(me, post, PostReactionType.values()[0]);
        s.recordPostComment(me, post, UUID.randomUUID());
        s.recordPostSaved(me, post);
        verify(rows, times(3)).save(any());                             // likes, comments, saves: always written
        verify(byType, times(3)).save(any());
        verify(lookup, times(3)).save(any());
    }

    @Test void notPausedWritesHistoryAsBefore() {
        when(settings.isHistoryPaused(me)).thenReturn(false);
        UserActivityServiceImpl s = activityLog();
        s.recordReelWatch(me, post, 12);
        s.recordGlobalSearch(me, "olive", "ALL", 3);
        verify(rows, times(2)).save(any());
    }
}
