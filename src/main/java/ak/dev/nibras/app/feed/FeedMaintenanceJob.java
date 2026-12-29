package ak.dev.nibras.app.feed;

import ak.dev.nibras.app.admin.ops.JobPauseRegistry;
import ak.dev.nibras.app.admin.ops.JobRunRecorder;
import ak.dev.nibras.app.feed.store.FeedLogStore;
import ak.dev.nibras.app.feed.store.ProfileVisitStore;
import ak.dev.nibras.app.feed.store.TopicScoreStore;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;

/**
 * Nightly upkeep of the feed (spec §9 "gradually reduce its affinity", §23 "delete or anonymize raw events on a defined
 * retention schedule"):
 *
 * <ul>
 *   <li><b>interest decay</b> — short-term topic interest fades in a couple of days, long-term over months, so an old
 *       interest is never permanent and a returning user is rebuilt from recent AND durable behaviour;</li>
 *   <li><b>retention</b> — raw impressions 90 days, delivered-story log 30 days, social activity 30 days (the social window
 *       is at most 7), retracted rows and undone feedback 7–30 days, comment-quality cache 14 days, reel watch events
 *       90 days. Aggregates (topic scores, relationship strength, test-pool counters) stay.</li>
 * </ul>
 */
@Slf4j
@Component
public class FeedMaintenanceJob {

    private static final String JOB = "feed-maintenance";

    private final TopicScoreStore topicScores;
    private final FeedLogStore logStore;
    private final NamedParameterJdbcTemplate jdbc;
    private final JobRunRecorder recorder;
    private final JobPauseRegistry pause;
    private final ProfileVisitStore profileVisits;

    public FeedMaintenanceJob(TopicScoreStore topicScores, FeedLogStore logStore, NamedParameterJdbcTemplate jdbc,
                              JobRunRecorder recorder, JobPauseRegistry pause, ProfileVisitStore profileVisits) {
        this.profileVisits = profileVisits;
        this.topicScores = topicScores; this.logStore = logStore; this.jdbc = jdbc; this.recorder = recorder; this.pause = pause;
    }

    @Scheduled(cron = "${app.feed.maintenance-cron:0 10 3 * * *}")
    public void nightly() {
        if (pause.isPaused(JOB)) return;
        recorder.record(JOB, null, this::run);
    }

    JobRunRecorder.JobStats run() {
        Instant now = Instant.now();
        int touched = topicScores.decay(0.70, 0.988);        // ≈ 2-day half-life short-term, ≈ 60-day long-term
        int purged = logStore.purgeBefore(now.minus(Duration.ofDays(90)), now.minus(Duration.ofDays(30)));
        LocalDateTime d30 = LocalDateTime.ofInstant(now.minus(Duration.ofDays(30)), ZoneOffset.UTC);
        LocalDateTime d14 = LocalDateTime.ofInstant(now.minus(Duration.ofDays(14)), ZoneOffset.UTC);
        LocalDateTime d7 = LocalDateTime.ofInstant(now.minus(Duration.ofDays(7)), ZoneOffset.UTC);
        LocalDateTime d90 = LocalDateTime.ofInstant(now.minus(Duration.ofDays(90)), ZoneOffset.UTC);
        purged += jdbc.update("DELETE FROM social_activity WHERE created_at < :t OR (revoked_at IS NOT NULL AND revoked_at < :r)",
                new MapSqlParameterSource("t", d30).addValue("r", d7));
        purged += jdbc.update("DELETE FROM feed_feedback WHERE undone_at IS NOT NULL AND undone_at < :t",
                new MapSqlParameterSource("t", d30));
        purged += jdbc.update("DELETE FROM comment_quality WHERE computed_at < :t", new MapSqlParameterSource("t", d14));
        purged += jdbc.update("DELETE FROM reel_views WHERE created_at < :t", new MapSqlParameterSource("t", d90));
        try { purged += profileVisits.purge(); } catch (Exception e) { log.debug("[FEED-MAINTENANCE] profile visits purge skipped: {}", e.getMessage()); }
        log.info("[FEED-MAINTENANCE] decayed {} topic scores, purged {} raw rows", touched, purged);
        return new JobRunRecorder.JobStats(touched + purged, 0);
    }
}
