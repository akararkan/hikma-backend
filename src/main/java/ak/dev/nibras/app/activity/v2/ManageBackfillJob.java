package ak.dev.nibras.app.activity.v2;

import ak.dev.nibras.app.admin.ops.JobPauseRegistry;
import com.datastax.oss.driver.api.core.cql.Row;
import com.datastax.oss.driver.api.core.cql.SimpleStatement;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.cassandra.core.cql.CqlOperations;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Fills the two tables of the manage tabs from data that already exists (docs/activity-manage/PHASE1_BACKEND.md, "Backfill").
 *
 * <ul>
 *   <li>{@code comments_by_author} from {@code comment_lookup} (author, time, post, parent, is_reply): every comment and reply.</li>
 *   <li>{@code comment_reactions_by_user} from {@code comment_reactions_by_comment} (+ {@code comment_lookup} for the post id).</li>
 * </ul>
 *
 * <p><b>Idempotent.</b> Every write is a plain upsert of the same primary key, so a second run, a run after a crash, or a run while
 * the app writes new comments changes nothing it should not; there is no read-modify-write. <b>Batched and gentle.</b> The source is
 * read with driver paging ({@value #PAGE} rows per page, never the whole table in memory), written row by row, optionally with a pause
 * between pages ({@code app.activity-manage.backfill.pause-ms}). <b>Pausable.</b> The ops switch {@code activity-manage-backfill}
 * (see {@link JobPauseRegistry}) is checked between pages: a paused run stops where it is and a later run starts over harmlessly.
 * <b>Read-only on the sources;</b> it only ever inserts into the two new tables. <b>Logs counts only.</b></p>
 *
 * <p>How the owner runs it, and when, is in docs/activity-manage/PHASE1_BACKEND.md (start the app once with
 * {@code --app.activity-manage.backfill.run=true}; see {@link ManageBackfillRunner}). It is NOT scheduled and does not run on its own.</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class ManageBackfillJob {

    public static final String JOB = "activity-manage-backfill";
    static final int PAGE = 500;
    static final String LOCK = "manage-backfill";

    private final CqlOperations     cql;
    private final JobPauseRegistry  jobPause;
    private final ActivityRedisState redisState;

    @org.springframework.beans.factory.annotation.Value("${app.activity-manage.backfill.pause-ms:0}")
    private long pauseMs = 0;
    @org.springframework.beans.factory.annotation.Value("${app.activity-manage.backfill.dry-run:false}")
    private boolean dryRun = false;

    /** What one run did. {@code stopped} is true when the pause switch ended it early. */
    public record Result(long comments, long commentLikes, long skipped, boolean stopped, boolean dryRun) {}

    /** Runs both steps; returns what was read and written. Safe to call again at any time. */
    public Result run() {
        String token = redisState.tryLock(LOCK, Duration.ofHours(12));
        if (token == null) {
            log.warn("[ACTIVITY-MANAGE-BACKFILL] another run holds the lock (or Redis is unreachable); nothing done");
            return new Result(0, 0, 0, true, dryRun);
        }
        try {
            return runLocked();
        } finally {
            redisState.unlock(LOCK, token);
        }
    }

    /** The two steps without the lock (tests). */
    Result runLocked() {
        long started = System.nanoTime();
        AtomicLong comments = new AtomicLong(), likes = new AtomicLong(), skipped = new AtomicLong();
        boolean stopped = false;

        log.info("[ACTIVITY-MANAGE-BACKFILL] start dryRun={}", dryRun);
        stopped = copyComments(comments, skipped);
        if (!stopped) stopped = copyCommentLikes(likes, skipped);
        log.info("[ACTIVITY-MANAGE-BACKFILL] done comments={} commentLikes={} skipped={} stopped={} dryRun={} in {} s",
                comments.get(), likes.get(), skipped.get(), stopped, dryRun, (System.nanoTime() - started) / 1_000_000_000L);
        return new Result(comments.get(), likes.get(), skipped.get(), stopped, dryRun);
    }

    /** @return true when the pause switch stopped the step. */
    private boolean copyComments(AtomicLong written, AtomicLong skipped) {
        SimpleStatement scan = SimpleStatement.builder(
                "SELECT comment_id, author_id, created_at, post_id, parent_id, is_reply FROM comment_lookup")
                .setPageSize(PAGE).build();
        long[] seen = {0};
        boolean[] stop = {false};
        cql.query(scan, (com.datastax.oss.driver.api.core.cql.Row row) -> {
            if (stop[0]) return;
            if (++seen[0] % PAGE == 0) {
                if (jobPause.isPaused(JOB)) { stop[0] = true; return; }
                pause();
            }
            UUID comment = row.getUuid("comment_id"), author = row.getUuid("author_id"), post = row.getUuid("post_id");
            Instant at = row.getInstant("created_at");
            if (comment == null || author == null || at == null || post == null) { skipped.incrementAndGet(); return; }
            if (!dryRun) {
                boolean reply = !row.isNull("is_reply") && row.getBoolean("is_reply");
                UUID parent = row.getUuid("parent_id");
                // never a null column: it would be a tombstone cell in the author's partition
                if (parent == null) cql.execute("INSERT INTO comments_by_author (author_id, created_at, comment_id, post_id, is_reply) VALUES (?, ?, ?, ?, ?)",
                        author, at, comment, post, reply);
                else cql.execute("INSERT INTO comments_by_author (author_id, created_at, comment_id, post_id, parent_id, is_reply) VALUES (?, ?, ?, ?, ?, ?)",
                        author, at, comment, post, parent, reply);
            }
            written.incrementAndGet();
        });
        return stop[0];
    }

    private boolean copyCommentLikes(AtomicLong written, AtomicLong skipped) {
        SimpleStatement scan = SimpleStatement.builder("SELECT comment_id, user_id, created_at FROM comment_reactions_by_comment")
                .setPageSize(PAGE).build();
        long[] seen = {0};
        boolean[] stop = {false};
        cql.query(scan, (com.datastax.oss.driver.api.core.cql.Row row) -> {
            if (stop[0]) return;
            if (++seen[0] % PAGE == 0) {
                if (jobPause.isPaused(JOB)) { stop[0] = true; return; }
                pause();
            }
            UUID comment = row.getUuid("comment_id"), user = row.getUuid("user_id");
            Instant at = row.getInstant("created_at");
            if (comment == null || user == null || at == null) { skipped.incrementAndGet(); return; }
            // The post id is not in the likes table; the comment's lookup row has it. A like of a comment that is gone has no place to go.
            java.util.List<UUID> posts = cql.queryForList("SELECT post_id FROM comment_lookup WHERE comment_id = ?", UUID.class, comment);
            UUID post = posts.isEmpty() ? null : posts.get(0);
            if (post == null) { skipped.incrementAndGet(); return; }
            if (!dryRun) {
                cql.execute("INSERT INTO comment_reactions_by_user (user_id, created_at, comment_id, post_id) VALUES (?, ?, ?, ?)",
                        user, at, comment, post);
            }
            written.incrementAndGet();
        });
        return stop[0];
    }

    private void pause() {
        if (pauseMs <= 0) return;
        try { Thread.sleep(pauseMs); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }
}
