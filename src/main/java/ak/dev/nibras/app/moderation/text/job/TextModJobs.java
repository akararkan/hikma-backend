package ak.dev.nibras.app.moderation.text.job;

import ak.dev.nibras.app.admin.ops.JobPauseRegistry;
import ak.dev.nibras.app.admin.ops.JobRunRecorder;
import ak.dev.nibras.app.moderation.text.config.TextModProperties;
import ak.dev.nibras.app.moderation.text.service.RescanSink;
import ak.dev.nibras.app.moderation.text.service.TextModMetrics;
import ak.dev.nibras.app.moderation.text.service.TextModerationService;
import ak.dev.nibras.app.moderation.text.store.DecisionStore;
import ak.dev.nibras.app.moderation.text.store.ReviewStore;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;

/**
 * The scheduled work of text moderation v2. Every job is IDEMPOTENT (there is no ShedLock: two nodes may run the same one), honours the pause switch
 * of the ops board ({@link JobPauseRegistry}), writes one row of the job ledger and counts only.
 * <ul>
 *   <li>{@code modtext-purge} daily: delete expired text copies in {@code mod_text_review} (never a legal hold), decision rows older than the
 *       retention (12 months), and, only when the owner switched it on, the old raw text of the older pipeline;</li>
 *   <li>{@code modtext-name-recheck} nightly: names that are on the word list today make a review row (the name is never changed);</li>
 *   <li>{@code modtext-rescan-sweep} nightly: decisions of the last day that asked for a rescan and were lost are sent to the lane again.</li>
 * </ul>
 */
@Slf4j
@Component
public class TextModJobs {

    public static final String PURGE = "modtext-purge", NAME_RECHECK = "modtext-name-recheck", RESCAN_SWEEP = "modtext-rescan-sweep";
    static final int NAME_BATCH = 500, NAME_MAX = 200_000, SWEEP_BATCH = 500, SWEEP_PAGES = 40, SWEEP_DAYS = 3, NOTE_DAYS = 30;

    private final JobPauseRegistry pause;
    private final JobRunRecorder recorder;
    private final ReviewStore reviews;
    private final DecisionStore decisions;
    private final TextModerationService service;
    private final RescanSink rescan;
    private final TextModProperties props;
    private final TextModMetrics metrics;
    private final JdbcTemplate jdbc;
    private Clock clock = Clock.systemUTC();

    public TextModJobs(JobPauseRegistry pause, JobRunRecorder recorder, ReviewStore reviews, DecisionStore decisions, TextModerationService service,
                       RescanSink rescan, TextModProperties props, TextModMetrics metrics, JdbcTemplate jdbc) {
        this.pause = pause;
        this.recorder = recorder;
        this.reviews = reviews;
        this.decisions = decisions;
        this.service = service;
        this.rescan = rescan;
        this.props = props;
        this.metrics = metrics;
        this.jdbc = jdbc;
    }

    /** For the tests: the same job on a clock they can move. */
    public TextModJobs withClock(Clock c) {
        this.clock = c;
        return this;
    }

    @Scheduled(initialDelayString = "${app.moderation.text.jobs.purge-initial-delay-ms:300000}", fixedDelayString = "${app.moderation.text.jobs.purge-interval-ms:86400000}")
    public void scheduledPurge() {
        if (pause.isPaused(PURGE)) return;
        recorder.record(PURGE, null, () -> new JobRunRecorder.JobStats(purge(), 0));
    }

    @Scheduled(initialDelayString = "${app.moderation.text.jobs.name-initial-delay-ms:900000}", fixedDelayString = "${app.moderation.text.jobs.name-interval-ms:86400000}")
    public void scheduledNameRecheck() {
        if (pause.isPaused(NAME_RECHECK)) return;
        recorder.record(NAME_RECHECK, null, () -> new JobRunRecorder.JobStats(nameRecheck(), 0));
    }

    @Scheduled(initialDelayString = "${app.moderation.text.jobs.sweep-initial-delay-ms:600000}", fixedDelayString = "${app.moderation.text.jobs.sweep-interval-ms:86400000}")
    public void scheduledRescanSweep() {
        if (pause.isPaused(RESCAN_SWEEP)) return;
        recorder.record(RESCAN_SWEEP, null, () -> new JobRunRecorder.JobStats(rescanSweep(), 0));
    }

    // ───────────── the bodies (also called by the tests) ─────────────

    /** @return how many rows were removed or cleared */
    public int purge() {
        int n = 0;
        Instant now = clock.instant();
        if (props.getPurge().isReviews()) {
            int r = reviews.purgeExpired(now);
            n += r;
            if (r > 0) metrics.count("purge.reviews");
        }
        if (props.getDecisionRetentionDays() > 0) {
            int d = decisions.deleteOlderThan(now.minus(props.getDecisionRetentionDays(), ChronoUnit.DAYS));
            n += d;
            if (d > 0) metrics.count("purge.decisions");
        }
        n += scrubAppealNotes(now);
        if (props.legacyCaseTextPurgeOn()) n += purgeLegacyCaseText(now);
        return n;
    }

    /**
     * An appeal note is something the author typed about their own text, so it follows the 30-day rule of the review copy (it was kept for the
     * 12 months of the decision). The appeal row, its status and its answer stay; only the note is cleared. Never throws. A legal hold keeps it.
     */
    int scrubAppealNotes(Instant now) {
        try {
            return jdbc.update("UPDATE mod_text_appeal a SET note = NULL WHERE a.note IS NOT NULL AND a.created_at < ? AND NOT EXISTS "
                    + "(SELECT 1 FROM mod_text_review r WHERE r.decision_id = a.decision_id AND r.legal_hold)", java.sql.Timestamp.from(now.minus(NOTE_DAYS, ChronoUnit.DAYS)));
        } catch (RuntimeException e) {
            metrics.count("purge.notes_failed");
            return 0;
        }
    }

    /**
     * Clears the raw text the older pipeline kept in {@code moderation_case_fields.text} (the column is NOT NULL, so the text becomes an empty string)
     * for cases older than the retention. OFF by default (PHASE0 X13): the owner and the lawyer decide how long old rows must be kept.
     */
    int purgeLegacyCaseText(Instant now) {
        int days = Math.max(1, props.getLegacyCaseTextRetentionDays());
        int n = jdbc.update("UPDATE moderation_case_fields f SET text = '' FROM moderation_cases c WHERE c.id = f.case_id AND f.text <> '' AND c.submitted_at < ?",
                java.time.LocalDateTime.now().minusDays(days));
        if (n > 0) metrics.count("purge.legacy_case_text");
        return n;
    }

    /** @return how many names made a new review row */
    public int nameRecheck() {
        int made = 0, seen = 0;
        UUID after = new UUID(0, 0);
        while (seen < NAME_MAX) {
            List<Object[]> rows = jdbc.query("SELECT id, username, fname, lname FROM users WHERE deleted_at IS NULL AND id > ? ORDER BY id LIMIT ?",
                    (rs, i) -> new Object[]{rs.getObject("id", UUID.class), rs.getString("username"), rs.getString("fname"), rs.getString("lname")}, after, NAME_BATCH);
            if (rows.isEmpty()) break;
            for (Object[] r : rows) {
                UUID id = (UUID) r[0];
                after = id;
                seen++;
                if (service.recheckName(id, "username", (String) r[1])) made++;
                String full = ((r[2] == null ? "" : r[2]) + " " + (r[3] == null ? "" : r[3])).trim();
                if (service.recheckName(id, "display_name", full)) made++;
            }
            if (rows.size() < NAME_BATCH) break;
        }
        if (made > 0) metrics.count("name_recheck.flagged");
        return made;
    }

    /**
     * @return how many decisions were sent to the lane again. Looks back {@link #SWEEP_DAYS} days and reads on, page after page (oldest first), so a
     * model outage with thousands of lost rescans is caught up over a few nights instead of the later ones falling out of a 500-row window.
     */
    public int rescanSweep() {
        Instant now = clock.instant();
        Instant before = now.minus(1, ChronoUnit.MINUTES);
        Instant from = now.minus(SWEEP_DAYS, ChronoUnit.DAYS);
        int sent = 0;
        java.util.Set<UUID> seen = new java.util.HashSet<>();
        for (int page = 0; page < SWEEP_PAGES; page++) {
            List<DecisionStore.Row> rows = decisions.rescanCandidates(from, before, SWEEP_BATCH);
            if (rows.isEmpty()) break;
            int fresh = 0;
            for (DecisionStore.Row r : rows) {
                if (!seen.add(r.id())) continue;
                rescan.request(r.entityType(), r.entityRef(), r.id());
                fresh++;
            }
            sent += fresh;
            if (rows.size() < SWEEP_BATCH || fresh == 0) break;
            from = rows.get(rows.size() - 1).createdAt();                              // the next page starts at the last one read; rows already asked are skipped
        }
        return sent;
    }
}
