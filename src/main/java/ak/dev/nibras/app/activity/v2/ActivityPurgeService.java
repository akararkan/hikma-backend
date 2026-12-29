package ak.dev.nibras.app.activity.v2;

import ak.dev.nibras.app.activity.cassandra.entity.ReelViewEntity;
import ak.dev.nibras.app.activity.cassandra.entity.UserActivityByTypeEntity;
import ak.dev.nibras.app.activity.cassandra.repository.ActivityLookupRepository;
import ak.dev.nibras.app.activity.cassandra.repository.ReelViewCassandraRepository;
import ak.dev.nibras.app.activity.cassandra.repository.UserActivityByTypeRepository;
import ak.dev.nibras.app.activity.cassandra.repository.UserActivityCassandraRepository;
import ak.dev.nibras.app.activity.enums.UserActivityType;
import ak.dev.nibras.app.activity.v2.cassandra.ActivityReelPingRepository;
import ak.dev.nibras.app.activity.v2.cassandra.ActivityTypePageRepository;
import ak.dev.nibras.app.activity.v2.cassandra.ActivityViewByUserEntity;
import ak.dev.nibras.app.activity.v2.cassandra.ActivityViewByUserRepository;
import ak.dev.nibras.app.activity.v2.cassandra.ActivityViewStateEntity;
import ak.dev.nibras.app.activity.v2.cassandra.ActivityViewStateRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Auto-delete (docs/activity/ACTIVITY_API.md, "Auto-delete applies to watch history and search history only") and the
 * account-deletion cascade for the v2 tables.
 *
 * <p>The job runs on one instance at a time (a Redis lock with a TTL; without Redis it skips the run), touches only
 * users whose {@code auto_delete_days} is set, and deletes in batches of {@value #BATCH} until nothing older than the
 * user's cutoff is left. It removes watch and search history only: the v2 view rows, the legacy per-watch
 * {@code reel_views_by_user} rows, and the activity-log rows of the types pause also stops (views and searches).
 * Likes, comments, saves and every other log type are never touched.</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ActivityPurgeService {

    static final int BATCH = 1_000;
    /** Per user, per kind, per run: 100 batches. A larger backlog continues on the next run. */
    static final int MAX_BATCHES = 100;
    static final String LOCK = "auto-delete";
    static final Duration LOCK_TTL = Duration.ofMinutes(30);

    /** Activity-log types that are watch or search history (the same set pause stops). */
    static final List<String> HISTORY_TYPES = List.of(
            UserActivityType.REEL_WATCH.name(), UserActivityType.STORY_VIEWED.name(),
            UserActivityType.PROFILE_VIEW.name(), UserActivityType.GLOBAL_SEARCH.name(),
            UserActivityType.HASHTAG_SEARCH.name());

    private final ActivitySettingsStore           settingsStore;
    private final ActivitySettingsService         settings;
    private final ActivityViewByUserRepository    viewTimes;
    private final ActivityViewStateRepository     viewStates;
    private final ActivityTypePageRepository      typePages;
    private final UserActivityCassandraRepository activityRows;
    private final UserActivityByTypeRepository    activityTypeRows;
    private final ActivityLookupRepository        activityLookups;
    private final ActivityReelPingRepository      reelPings;
    private final ReelViewCassandraRepository     reelViews;
    private final ActivityRedisState              redisState;

    @Value("${app.activity.auto-delete.enabled:true}")
    boolean enabled = true;

    Clock clock = Clock.systemUTC();

    @Scheduled(cron = "${app.activity.auto-delete.cron:0 20 4 * * *}")
    public void scheduledRun() {
        if (!enabled) return;
        runOnce();
    }

    /** @return rows removed, or -1 when another instance holds the lock. */
    public long runOnce() {
        String token = redisState.tryLock(LOCK, LOCK_TTL);
        if (token == null) {
            log.info("[ACTIVITY] auto-delete skipped: lock held elsewhere or unavailable");
            return -1;
        }
        long started = System.nanoTime(), removed = 0;
        int users = 0;
        try {
            UUID after = null;
            while (true) {
                List<ActivitySettingsStore.AutoDelete> page = settingsStore.autoDeletePage(after, BATCH);
                for (ActivitySettingsStore.AutoDelete u : page) {
                    after = u.userId();
                    if (!ActivitySettingsService.AUTO_DELETE_DAYS.contains(u.days())) continue;
                    try {
                        removed += purgeOlderThan(u.userId(), clock.instant().minus(Duration.ofDays(u.days())));
                        users++;
                    } catch (RuntimeException e) {
                        log.warn("[ACTIVITY] auto-delete failed for {}: {}", u.userId(), e.getClass().getSimpleName());
                    }
                }
                if (page.size() < BATCH) break;
            }
        } finally {
            redisState.unlock(LOCK, token);
        }
        log.info("[ACTIVITY] auto-delete done: users={} rows={} in {} ms", users, removed,
                (System.nanoTime() - started) / 1_000_000);
        return removed;
    }

    /** Removes this user's watch and search history older than {@code cutoff}. */
    public long purgeOlderThan(UUID userId, Instant cutoff) {
        long n = 0;
        // v2 view rows (time row, and its state when the state still points at it)
        for (int b = 0; b < MAX_BATCHES; b++) {
            List<ActivityViewByUserEntity> rows = viewTimes.olderThan(userId, cutoff, BATCH);
            for (ActivityViewByUserEntity r : rows) {
                viewTimes.deleteRow(userId, r.getLastViewedAt(), r.getContentType(), r.getContentId());
                ActivityViewStateEntity s = viewStates.find(userId, r.getContentType(), r.getContentId()).orElse(null);
                if (s != null && (s.getLastViewedAt() == null || !s.getLastViewedAt().isAfter(r.getLastViewedAt()))) {
                    viewStates.deleteRow(userId, r.getContentType(), r.getContentId());
                }
                n++;
            }
            if (rows.size() < BATCH) break;
        }
        // activity-log history rows: all three tables
        for (String type : HISTORY_TYPES) {
            for (int b = 0; b < MAX_BATCHES; b++) {
                List<UserActivityByTypeEntity> rows = typePages.olderThan(userId, type, cutoff, BATCH);
                for (UserActivityByTypeEntity r : rows) {
                    activityRows.delete(userId, r.getCreatedAt(), r.getActivityId());
                    activityTypeRows.delete(userId, type, r.getCreatedAt(), r.getActivityId());
                    activityLookups.deleteById(r.getActivityId());
                    n++;
                }
                if (rows.size() < BATCH) break;
            }
        }
        // legacy per-watch reel rows
        for (int b = 0; b < MAX_BATCHES; b++) {
            List<ReelViewEntity> rows = reelPings.olderThan(userId, cutoff, BATCH);
            for (ReelViewEntity r : rows) {
                reelViews.delete(userId, r.getCreatedAt(), r.getReelViewId());
                n++;
            }
            if (rows.size() < BATCH) break;
        }
        if (n > 0) redisState.evictCounts(userId);
        return n;
    }

    /** Account deletion (brief privacy rule 11): all v2 view rows and the settings row. Search rows go with the log. */
    public void purgeAccount(UUID userId) {
        viewTimes.deletePartition(userId);
        viewStates.deletePartition(userId);
        settingsStore.delete(userId);
        settings.forget(userId);
        redisState.evictCounts(userId);
    }
}
