package ak.dev.nibras.app.post.actions;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;

/**
 * The purge schedule ({@code post_purge_queue}, Liquibase 048): when a soft-deleted post's rows go, which stored files are still
 * to be removed (retried until they are), and whether a hidden copy stays for the moderators. A row exists only while there is work.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class PostPurgeQueue {

    public static final String PENDING = "PENDING";
    public static final String FILES_PENDING = "FILES_PENDING";

    /** One queue row. {@code mediaRefs} is only filled in the FILES_PENDING state. */
    public record Entry(UUID postId, UUID authorId, Instant purgeAfter, String state, boolean moderatorHold,
                        Instant holdUntil, List<String> mediaRefs, int attempts) { }

    private final NamedParameterJdbcTemplate jdbc;

    /** Schedules (or re-schedules) the purge of a post. */
    public void schedule(UUID postId, UUID authorId, Instant purgeAfter) {
        jdbc.update("INSERT INTO post_purge_queue (post_id, author_id, purge_after) VALUES (:p, :a, :t) "
                        + "ON CONFLICT (post_id) DO UPDATE SET purge_after = EXCLUDED.purge_after, state = 'PENDING', "
                        + "moderator_hold = false, hold_until = NULL, media_refs = NULL, attempts = 0, checked_at = NULL",
                new MapSqlParameterSource().addValue("p", postId).addValue("a", authorId).addValue("t", ts(purgeAfter)));
    }

    /** Every post of this author that is waiting in the queue and has not been emptied yet (account erasure). */
    public List<UUID> pendingPostsOf(UUID authorId) {
        return jdbc.query("SELECT post_id FROM post_purge_queue WHERE author_id = :a AND state = 'PENDING'",
                new MapSqlParameterSource("a", authorId), (rs, i) -> rs.getObject("post_id", UUID.class));
    }

    /** A restore: nothing to purge any more. */
    public void cancel(UUID postId) {
        jdbc.update("DELETE FROM post_purge_queue WHERE post_id = :p", new MapSqlParameterSource("p", postId));
    }

    /** "Delete forever" while a report is open: keep the hidden copy until the report closes or {@code holdUntil}. */
    public void hold(UUID postId, UUID authorId, Instant holdUntil) {
        jdbc.update("INSERT INTO post_purge_queue (post_id, author_id, purge_after, moderator_hold, hold_until) VALUES (:p, :a, :t, true, :t) "
                        + "ON CONFLICT (post_id) DO UPDATE SET moderator_hold = true, hold_until = EXCLUDED.hold_until, "
                        + "purge_after = EXCLUDED.purge_after, state = 'PENDING'",
                new MapSqlParameterSource().addValue("p", postId).addValue("a", authorId).addValue("t", ts(holdUntil)));
    }

    /** Rows whose rows are due (or held ones, checked every run). */
    public List<Entry> due(Instant now, int limit) {
        return jdbc.query("SELECT post_id, author_id, purge_after, state, moderator_hold, hold_until, attempts FROM post_purge_queue "
                        + "WHERE state = 'PENDING' AND (purge_after <= :now OR moderator_hold) ORDER BY checked_at NULLS FIRST, purge_after LIMIT :n",
                new MapSqlParameterSource().addValue("now", ts(now)).addValue("n", limit), (rs, i) -> new Entry(
                        rs.getObject("post_id", UUID.class), rs.getObject("author_id", UUID.class),
                        rs.getTimestamp("purge_after").toInstant(), rs.getString("state"), rs.getBoolean("moderator_hold"),
                        rs.getTimestamp("hold_until") == null ? null : rs.getTimestamp("hold_until").toInstant(), List.of(), rs.getInt("attempts")));
    }

    /** Rows whose database rows are gone but whose files are not yet. */
    public List<Entry> filesPending(int limit) {
        return jdbc.query("SELECT post_id, author_id, purge_after, state, moderator_hold, hold_until, media_refs, attempts FROM post_purge_queue "
                        + "WHERE state = 'FILES_PENDING' ORDER BY attempts, purge_after LIMIT :n",
                new MapSqlParameterSource("n", limit), (rs, i) -> {
                    String[] refs = (String[]) rs.getArray("media_refs").getArray();
                    return new Entry(rs.getObject("post_id", UUID.class), rs.getObject("author_id", UUID.class),
                            rs.getTimestamp("purge_after").toInstant(), rs.getString("state"), rs.getBoolean("moderator_hold"),
                            null, new ArrayList<>(Arrays.asList(refs)), rs.getInt("attempts"));
                });
    }

    /** The rows are marked purged: from now on only the listed files are left to remove. */
    public void markFilesPending(UUID postId, UUID authorId, List<String> refs) {
        jdbc.update("INSERT INTO post_purge_queue (post_id, author_id, purge_after, state, media_refs) "
                        + "VALUES (:p, :a, now(), 'FILES_PENDING', CAST(:r AS text[])) "
                        + "ON CONFLICT (post_id) DO UPDATE SET state = 'FILES_PENDING', media_refs = CAST(:r AS text[]), moderator_hold = false",
                new MapSqlParameterSource().addValue("p", postId).addValue("a", authorId)
                        .addValue("r", refs.toArray(new String[0])));
    }

    /** Some files could not be removed: keep only those, count the attempt. */
    public void filesRemaining(UUID postId, List<String> refs) {
        jdbc.update("UPDATE post_purge_queue SET media_refs = CAST(:r AS text[]), attempts = attempts + 1 WHERE post_id = :p",
                new MapSqlParameterSource().addValue("p", postId).addValue("r", refs.toArray(new String[0])));
    }

    /** The job looked at this row and left it (an open report): it goes to the back of the queue so it cannot starve the rows behind it. */
    public void checked(UUID postId, Instant at) {
        jdbc.update("UPDATE post_purge_queue SET checked_at = :t WHERE post_id = :p",
                new MapSqlParameterSource().addValue("p", postId).addValue("t", ts(at)));
    }

    /** The post row has nothing left to list, but a run that is still removing files keeps its FILES_PENDING row (review L1). */
    public void doneUnlessFilesPending(UUID postId) {
        jdbc.update("DELETE FROM post_purge_queue WHERE post_id = :p AND state <> 'FILES_PENDING'", new MapSqlParameterSource("p", postId));
    }

    /** Everything is gone: the row is removed. */
    public void done(UUID postId) {
        cancel(postId);
    }

    private static Timestamp ts(Instant i) { return Timestamp.from(i); }
}
