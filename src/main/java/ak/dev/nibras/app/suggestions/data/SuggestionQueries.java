package ak.dev.nibras.app.suggestions.data;

import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * The SQL behind suggested accounts (docs/suggestions/BRIEF.md Appendix E, on the real schema). Parameters only,
 * never string-built. Keyset paging only, never OFFSET. src/test/sql/suggestions_test.py runs these exact strings
 * against a throwaway database, so a changed query is what gets tested.
 *
 * <p>Every list query applies the safety rules itself; {@link #FACTS} reads them again for each page the app is
 * given, so a cached list can never bring back someone who blocked the viewer, opted out or was suspended.</p>
 *
 * <p>Timestamps without a time zone ({@code users.created_at}, {@code suspended_until}, {@code followed_at},
 * {@code reports.created_at}) are written by the JVM's local clock, so they are compared with {@code :now}, the same
 * clock, never with the database's. Columns with a time zone use {@code now()}.</p>
 */
@Repository
@RequiredArgsConstructor
public class SuggestionQueries {

    /** S1. Friends of friends: accounts followed by the 500 people the viewer followed most recently, by count. */
    static final String S1_FRIENDS_OF_FRIENDS = """
            SELECT f2.following_id AS candidate_id, count(*) AS mutual
              FROM (SELECT following_id FROM user_follows
                     WHERE follower_id = :me
                     ORDER BY followed_at DESC LIMIT 500) f1
              JOIN user_follows f2 ON f2.follower_id = f1.following_id
              JOIN users u ON u.id = f2.following_id
             WHERE f2.following_id <> :me
               AND u.deleted_at IS NULL AND u.is_enabled AND u.is_account_non_locked
               AND (u.suspended_until IS NULL OR u.suspended_until <= :now)
               AND NOT EXISTS (SELECT 1 FROM user_suggestion_settings ss WHERE ss.user_id = u.id AND NOT ss.suggest_me)
               AND NOT EXISTS (SELECT 1 FROM user_follows x WHERE x.follower_id = :me AND x.following_id = f2.following_id)
               AND NOT EXISTS (SELECT 1 FROM follow_requests fr WHERE fr.requester_id = :me AND fr.target_id = f2.following_id)
               AND NOT EXISTS (SELECT 1 FROM user_blocks b WHERE (b.blocker_id = :me AND b.blocked_id = f2.following_id)
                                                          OR (b.blocker_id = f2.following_id AND b.blocked_id = :me))
               AND NOT EXISTS (SELECT 1 FROM suggestion_dismissals d WHERE d.user_id = :me AND d.candidate_id = f2.following_id
                                  AND (d.forever OR d.dismissed_at > now() - interval '60 days'))
             GROUP BY f2.following_id
             ORDER BY mutual DESC, f2.following_id
             LIMIT :n""";

    /** S2. Follow back: people who follow the viewer and whom the viewer does not follow. Newest first, keyset. */
    static final String S2_FOLLOW_BACK = """
            SELECT f.follower_id AS candidate_id, f.followed_at
              FROM user_follows f
              JOIN users u ON u.id = f.follower_id
             WHERE f.following_id = :me
               AND u.deleted_at IS NULL AND u.is_enabled AND u.is_account_non_locked
               AND (u.suspended_until IS NULL OR u.suspended_until <= :now)
               AND (CAST(:cur_at AS timestamp) IS NULL
                    OR (f.followed_at, f.follower_id) < (CAST(:cur_at AS timestamp), CAST(:cur_id AS uuid)))
               AND NOT EXISTS (SELECT 1 FROM user_follows x WHERE x.follower_id = :me AND x.following_id = f.follower_id)
               AND NOT EXISTS (SELECT 1 FROM follow_requests fr WHERE fr.requester_id = :me AND fr.target_id = f.follower_id)
               AND NOT EXISTS (SELECT 1 FROM user_blocks b WHERE (b.blocker_id = :me AND b.blocked_id = f.follower_id)
                                                          OR (b.blocker_id = f.follower_id AND b.blocked_id = :me))
             ORDER BY f.followed_at DESC, f.follower_id DESC
             LIMIT :n""";

    /**
     * S3. Popular: famous by BRIEF §5.3 (1,000 followers, 30 days old, 4 posts in 30 days, 1% engagement, an avatar),
     * not followed, not requested, not blocked, not dismissed. Keyset on (followers_count, user_id). The 1,000 is a
     * literal so the partial index idx_user_reach_stats_famous can serve it; SuggestionQueriesTest pins it to the
     * rules' DEFAULT_POLICY.
     */
    static final String S3_POPULAR = """
            SELECT s.user_id AS candidate_id, s.followers_count
              FROM user_reach_stats s
              JOIN users u ON u.id = s.user_id
              JOIN user_profiles p ON p.user_id = s.user_id
             WHERE s.user_id <> :me
               AND s.followers_count >= 1000
               AND u.created_at <= CAST(:now AS timestamp) - interval '30 days'
               AND s.posts_30d >= 4 AND s.engagement_rate >= 0.01
               AND p.avatar_url IS NOT NULL AND p.avatar_url <> ''
               AND NOT COALESCE(p.is_profile_locked, false)
               AND u.deleted_at IS NULL AND u.is_enabled AND u.is_account_non_locked
               AND (u.suspended_until IS NULL OR u.suspended_until <= :now)
               AND NOT EXISTS (SELECT 1 FROM user_suggestion_settings ss WHERE ss.user_id = u.id AND NOT ss.suggest_me)
               AND (CAST(:cur_count AS integer) IS NULL
                    OR (s.followers_count, s.user_id) < (CAST(:cur_count AS integer), CAST(:cur_id AS uuid)))
               AND NOT EXISTS (SELECT 1 FROM user_follows x WHERE x.follower_id = :me AND x.following_id = s.user_id)
               AND NOT EXISTS (SELECT 1 FROM follow_requests fr WHERE fr.requester_id = :me AND fr.target_id = s.user_id)
               AND NOT EXISTS (SELECT 1 FROM user_blocks b WHERE (b.blocker_id = :me AND b.blocked_id = s.user_id)
                                                          OR (b.blocker_id = s.user_id AND b.blocked_id = :me))
               AND NOT EXISTS (SELECT 1 FROM suggestion_dismissals d WHERE d.user_id = :me AND d.candidate_id = s.user_id
                                  AND (d.forever OR d.dismissed_at > now() - interval '60 days'))
             ORDER BY s.followers_count DESC, s.user_id DESC
             LIMIT :n""";

    /** Shared interests: people who follow the same tags as the viewer, by how many. */
    static final String S_INTERESTS = """
            SELECT t2.user_id AS candidate_id, count(*) AS shared
              FROM tag_follows t1
              JOIN tag_follows t2 ON t2.tag_id = t1.tag_id AND t2.user_id <> t1.user_id
             WHERE t1.user_id = :me
             GROUP BY t2.user_id
             ORDER BY shared DESC, t2.user_id
             LIMIT :n""";

    /** S4. X or "Don't suggest again". Safe to repeat; forever never goes back to false. */
    static final String S4_DISMISS = """
            INSERT INTO suggestion_dismissals (user_id, candidate_id, dismissed_at, forever)
            VALUES (:me, :cand, now(), :forever)
            ON CONFLICT (candidate_id, user_id) DO UPDATE
               SET dismissed_at = now(), forever = suggestion_dismissals.forever OR EXCLUDED.forever""";

    /** Undo: the dismissal goes away entirely. */
    static final String UNDO_DISMISS = """
            DELETE FROM suggestion_dismissals WHERE user_id = :me AND candidate_id = :cand""";

    /** "Clear my dismissed suggestions". */
    static final String CLEAR_DISMISSALS = """
            DELETE FROM suggestion_dismissals WHERE user_id = :me""";

    /** S5. What the notification rules need: suggestion-type pushes in 24 h, and per kind the month count and last send. */
    static final String S5_LEDGER = """
            SELECT kind,
                   count(*) FILTER (WHERE sent_at > now() - interval '24 hours' AND kind <> 'follow_back') AS last_24h,
                   count(*) FILTER (WHERE sent_at > now() - interval '30 days') AS last_30d,
                   max(sent_at) AS last_sent
              FROM suggestion_notifications
             WHERE user_id = :me AND sent_at > now() - interval '30 days'
             GROUP BY kind""";

    /** S6. Record a send. A second friend_joined / popular_pick for the same pair, or the same event twice, is ignored. */
    static final String S6_RECORD = """
            INSERT INTO suggestion_notifications (user_id, kind, subject_id, event_key)
            VALUES (:me, :kind, :cand, :event_key)
            ON CONFLICT DO NOTHING
            RETURNING id""";

    /**
     * Everything the rules need about a set of accounts, as seen by the viewer. Read for every page, cached list or
     * not. {@code followers} is a live count (user_profiles.follower_count is never written).
     */
    static final String FACTS = """
            SELECT u.id, u.created_at,
                   (u.deleted_at IS NOT NULL OR NOT u.is_enabled OR NOT u.is_account_non_locked
                    OR (u.suspended_until IS NOT NULL AND u.suspended_until > :now)) AS suspended,
                   EXISTS (SELECT 1 FROM user_suggestion_settings ss WHERE ss.user_id = u.id AND NOT ss.suggest_me) AS opted_out,
                   COALESCE(pr.is_private, false) AS is_private,
                   COALESCE(p.is_profile_locked, false) AS locked,
                   (p.avatar_url IS NOT NULL AND p.avatar_url <> '') AS has_avatar,
                   EXISTS (SELECT 1 FROM user_follows x WHERE x.follower_id = :me AND x.following_id = u.id) AS following,
                   EXISTS (SELECT 1 FROM user_follows x WHERE x.follower_id = u.id AND x.following_id = :me) AS follows_viewer,
                   EXISTS (SELECT 1 FROM follow_requests fr WHERE fr.requester_id = :me AND fr.target_id = u.id) AS requested,
                   EXISTS (SELECT 1 FROM user_blocks b WHERE (b.blocker_id = :me AND b.blocked_id = u.id)
                                                      OR (b.blocker_id = u.id AND b.blocked_id = :me)) AS blocked,
                   EXISTS (SELECT 1 FROM user_restrictions r WHERE (r.restrictor_id = :me AND r.restricted_id = u.id)
                                                           OR (r.restrictor_id = u.id AND r.restricted_id = :me)) AS restricted,
                   d.dismissed_at, COALESCE(d.forever, false) AS forever,
                   (SELECT count(DISTINCT rp.reporter_id) FROM reports rp
                     WHERE rp.target_type = 'USER' AND rp.target_id = u.id
                       AND rp.created_at > CAST(:now AS timestamp) - interval '30 days') AS reports_30d,
                   (SELECT count(*) FROM user_follows x WHERE x.following_id = u.id) AS followers,
                   COALESCE(st.posts_30d, 0) AS posts_30d, COALESCE(st.engagement_rate, 0) AS engagement_rate,
                   lower(btrim(p.location)) AS location, u.age_group AS age_group
              FROM users u
              LEFT JOIN user_profiles p ON p.user_id = u.id
              LEFT JOIN user_account_privacy pr ON pr.user_id = u.id
              LEFT JOIN suggestion_dismissals d ON d.user_id = :me AND d.candidate_id = u.id
              LEFT JOIN user_reach_stats st ON st.user_id = u.id
             WHERE u.id IN (:ids)""";

    /** The viewer's own settings; no row means the defaults. */
    static final String SETTINGS = """
            SELECT suggest_me, notify_follow_back, notify_friend_joined, notify_weekly, notify_popular_pick,
                   quiet_start_hour, quiet_end_hour, time_zone
              FROM user_suggestion_settings WHERE user_id = :me""";

    static final String UPSERT_SETTINGS = """
            INSERT INTO user_suggestion_settings (user_id, suggest_me, notify_follow_back, notify_friend_joined,
                   notify_weekly, notify_popular_pick, quiet_start_hour, quiet_end_hour, time_zone, updated_at)
            VALUES (:me, :suggest_me, :follow_back, :friend_joined, :weekly, :popular_pick, :quiet_start, :quiet_end,
                   :time_zone, now())
            ON CONFLICT (user_id) DO UPDATE SET
                   suggest_me = EXCLUDED.suggest_me, notify_follow_back = EXCLUDED.notify_follow_back,
                   notify_friend_joined = EXCLUDED.notify_friend_joined, notify_weekly = EXCLUDED.notify_weekly,
                   notify_popular_pick = EXCLUDED.notify_popular_pick, quiet_start_hour = EXCLUDED.quiet_start_hour,
                   quiet_end_hour = EXCLUDED.quiet_end_hour, time_zone = EXCLUDED.time_zone, updated_at = now()""";

    /**
     * S7. friend_joined (BRIEF.md §6.1): accounts that joined after :since and that at least :min people the viewer
     * follows already follow (there is no contact data, so this is the "strong mutual signal"). Only viewers who left
     * the switch on and whose phone time zone is known. Never someone blocked or restricted either way, opted out,
     * suspended, dismissed, already followed or asked, and never a second time for the same person. Keyset on
     * (viewer, joined).
     */
    static final String S7_FRIEND_JOINED = """
            SELECT v.follower_id AS viewer_id, n.id AS joined_id, n.created_at AS joined_at,
                   count(DISTINCT v.following_id) AS mutual
              FROM users n
              JOIN user_follows m ON m.following_id = n.id
              JOIN user_follows v ON v.following_id = m.follower_id
              JOIN user_suggestion_settings s ON s.user_id = v.follower_id
             WHERE n.created_at > :since
               AND n.deleted_at IS NULL AND n.is_enabled AND n.is_account_non_locked
               AND (n.suspended_until IS NULL OR n.suspended_until <= :now)
               AND s.notify_friend_joined AND s.time_zone IS NOT NULL
               AND v.follower_id <> n.id
               AND (v.follower_id, n.id) > (:after_viewer, :after_joined)
               AND NOT EXISTS (SELECT 1 FROM user_suggestion_settings o WHERE o.user_id = n.id AND NOT o.suggest_me)
               AND NOT EXISTS (SELECT 1 FROM user_follows x WHERE x.follower_id = v.follower_id AND x.following_id = n.id)
               AND NOT EXISTS (SELECT 1 FROM follow_requests fr WHERE fr.requester_id = v.follower_id AND fr.target_id = n.id)
               AND NOT EXISTS (SELECT 1 FROM user_blocks b WHERE (b.blocker_id = v.follower_id AND b.blocked_id = n.id)
                                                         OR (b.blocker_id = n.id AND b.blocked_id = v.follower_id))
               AND NOT EXISTS (SELECT 1 FROM user_restrictions r WHERE (r.restrictor_id = v.follower_id AND r.restricted_id = n.id)
                                                              OR (r.restrictor_id = n.id AND r.restricted_id = v.follower_id))
               AND NOT EXISTS (SELECT 1 FROM suggestion_dismissals d WHERE d.user_id = v.follower_id AND d.candidate_id = n.id)
               AND NOT EXISTS (SELECT 1 FROM suggestion_notifications sn
                                WHERE sn.user_id = v.follower_id AND sn.kind = 'friend_joined' AND sn.subject_id = n.id)
             GROUP BY v.follower_id, n.id
            HAVING count(DISTINCT v.following_id) >= :min
             ORDER BY v.follower_id, n.id
             LIMIT :n""";

    /** S8. Who asked for a job-sent kind (weekly_suggestions, popular_pick) and has a known phone time zone. Keyset on user_id. */
    static final String S8_AUDIENCE = """
            SELECT user_id, time_zone, quiet_start_hour, quiet_end_hour
              FROM user_suggestion_settings
             WHERE time_zone IS NOT NULL
               AND CASE CAST(:kind AS text) WHEN 'weekly_suggestions' THEN notify_weekly
                                            WHEN 'popular_pick' THEN notify_popular_pick ELSE false END
               AND user_id > :after
             ORDER BY user_id
             LIMIT :n""";

    /** Followers per account, for the stats job: only accounts with at least :min followers come back. */
    static final String FOLLOWER_COUNTS = """
            SELECT following_id AS user_id, count(*) AS followers
              FROM user_follows
             GROUP BY following_id
            HAVING count(*) >= :min""";

    /** The stats job writes one row per account it measured. */
    static final String UPSERT_STATS = """
            INSERT INTO user_reach_stats (user_id, followers_count, posts_30d, engagement_rate, refreshed_at)
            VALUES (:user_id, :followers, :posts, :engagement, now())
            ON CONFLICT (user_id) DO UPDATE SET followers_count = EXCLUDED.followers_count,
                   posts_30d = EXCLUDED.posts_30d, engagement_rate = EXCLUDED.engagement_rate, refreshed_at = now()""";

    /** Accounts the job no longer measured fall out of Popular at once (their row would otherwise keep them famous). */
    static final String DROP_STALE_STATS = """
            DELETE FROM user_reach_stats WHERE refreshed_at < :started""";

    private final NamedParameterJdbcTemplate jdbc;

    // ── reads ───────────────────────────────────────────────────────────────────────────────────────────────────

    public record Counted(UUID id, long count) {}
    public record Dated(UUID id, LocalDateTime at) {}

    public List<Counted> friendsOfFriends(UUID me, int n) {
        return jdbc.query(S1_FRIENDS_OF_FRIENDS, base(me).addValue("n", n),
                (rs, i) -> new Counted(rs.getObject("candidate_id", UUID.class), rs.getLong("mutual")));
    }

    public List<Dated> followBack(UUID me, LocalDateTime curAt, UUID curId, int n) {
        MapSqlParameterSource p = base(me).addValue("n", n)
                .addValue("cur_at", curAt == null ? null : Timestamp.valueOf(curAt), Types.TIMESTAMP)
                .addValue("cur_id", curAt == null ? null : curId, Types.OTHER);
        return jdbc.query(S2_FOLLOW_BACK, p,
                (rs, i) -> new Dated(rs.getObject("candidate_id", UUID.class), rs.getTimestamp("followed_at").toLocalDateTime()));
    }

    public List<Counted> popular(UUID me, Integer curCount, UUID curId, int n) {
        MapSqlParameterSource p = base(me).addValue("n", n)
                .addValue("cur_count", curCount, Types.INTEGER)
                .addValue("cur_id", curCount == null ? null : curId, Types.OTHER);
        return jdbc.query(S3_POPULAR, p,
                (rs, i) -> new Counted(rs.getObject("candidate_id", UUID.class), rs.getLong("followers_count")));
    }

    public List<Counted> sharedInterests(UUID me, int n) {
        return jdbc.query(S_INTERESTS, base(me).addValue("n", n),
                (rs, i) -> new Counted(rs.getObject("candidate_id", UUID.class), rs.getLong("shared")));
    }

    /** What the rules need about each account. Accounts that no longer exist are simply absent. */
    public record Facts(UUID id, LocalDateTime createdAt, boolean suspended, boolean optedOut, boolean isPrivate,
                        boolean locked, boolean hasAvatar, boolean following, boolean followsViewer, boolean requested,
                        boolean blocked, boolean restricted, Instant dismissedAt, boolean forever, int reports30d,
                        long followers, int posts30d, double engagementRate, String location, String ageGroup) {
        /** Without an age group: a legacy 'adult' account. */
        public Facts(UUID id, LocalDateTime createdAt, boolean suspended, boolean optedOut, boolean isPrivate,
                     boolean locked, boolean hasAvatar, boolean following, boolean followsViewer, boolean requested,
                     boolean blocked, boolean restricted, Instant dismissedAt, boolean forever, int reports30d,
                     long followers, int posts30d, double engagementRate, String location) {
            this(id, createdAt, suspended, optedOut, isPrivate, locked, hasAvatar, following, followsViewer, requested,
                    blocked, restricted, dismissedAt, forever, reports30d, followers, posts30d, engagementRate, location, "adult");
        }
    }

    public Map<UUID, Facts> facts(UUID me, Collection<UUID> ids) {
        Map<UUID, Facts> out = new LinkedHashMap<>();
        if (ids == null || ids.isEmpty()) return out;
        jdbc.query(FACTS, base(me).addValue("ids", new ArrayList<>(ids)), rs -> {
            Facts f = facts(rs);
            out.put(f.id(), f);
        });
        return out;
    }

    private static Facts facts(ResultSet rs) throws SQLException {
        Timestamp created = rs.getTimestamp("created_at");
        Timestamp dismissed = rs.getTimestamp("dismissed_at");
        return new Facts(rs.getObject("id", UUID.class), created == null ? null : created.toLocalDateTime(),
                rs.getBoolean("suspended"), rs.getBoolean("opted_out"), rs.getBoolean("is_private"),
                rs.getBoolean("locked"), rs.getBoolean("has_avatar"), rs.getBoolean("following"),
                rs.getBoolean("follows_viewer"), rs.getBoolean("requested"), rs.getBoolean("blocked"),
                rs.getBoolean("restricted"), dismissed == null ? null : dismissed.toInstant(), rs.getBoolean("forever"),
                rs.getInt("reports_30d"), rs.getLong("followers"), rs.getInt("posts_30d"),
                rs.getDouble("engagement_rate"), rs.getString("location"), rs.getString("age_group"));
    }

    // ── dismissals ──────────────────────────────────────────────────────────────────────────────────────────────

    public void dismiss(UUID me, UUID candidate, boolean forever) {
        jdbc.update(S4_DISMISS, new MapSqlParameterSource("me", me).addValue("cand", candidate).addValue("forever", forever));
    }

    public boolean undoDismiss(UUID me, UUID candidate) {
        return jdbc.update(UNDO_DISMISS, new MapSqlParameterSource("me", me).addValue("cand", candidate)) > 0;
    }

    public int clearDismissals(UUID me) {
        return jdbc.update(CLEAR_DISMISSALS, new MapSqlParameterSource("me", me));
    }

    // ── settings ────────────────────────────────────────────────────────────────────────────────────────────────

    public record Settings(boolean suggestMe, boolean followBack, boolean friendJoined, boolean weekly,
                           boolean popularPick, int quietStart, int quietEnd, String timeZone) {
        public static final Settings DEFAULTS = new Settings(true, true, true, true, false, 22, 8, null);
    }

    public Settings settings(UUID me) {
        List<Settings> rows = jdbc.query(SETTINGS, new MapSqlParameterSource("me", me), (rs, i) -> new Settings(
                rs.getBoolean("suggest_me"), rs.getBoolean("notify_follow_back"), rs.getBoolean("notify_friend_joined"),
                rs.getBoolean("notify_weekly"), rs.getBoolean("notify_popular_pick"), rs.getInt("quiet_start_hour"),
                rs.getInt("quiet_end_hour"), rs.getString("time_zone")));
        return rows.isEmpty() ? Settings.DEFAULTS : rows.get(0);
    }

    public void saveSettings(UUID me, Settings s) {
        jdbc.update(UPSERT_SETTINGS, new MapSqlParameterSource("me", me)
                .addValue("suggest_me", s.suggestMe()).addValue("follow_back", s.followBack())
                .addValue("friend_joined", s.friendJoined()).addValue("weekly", s.weekly())
                .addValue("popular_pick", s.popularPick()).addValue("quiet_start", (short) s.quietStart())
                .addValue("quiet_end", (short) s.quietEnd()).addValue("time_zone", s.timeZone(), Types.VARCHAR));
    }

    // ── notification ledger ─────────────────────────────────────────────────────────────────────────────────────

    public record LedgerRow(String kind, int last24h, int last30d, Instant lastSent) {}

    public List<LedgerRow> ledger(UUID me) {
        return jdbc.query(S5_LEDGER, new MapSqlParameterSource("me", me), (rs, i) -> new LedgerRow(
                rs.getString("kind"), rs.getInt("last_24h"), rs.getInt("last_30d"),
                rs.getTimestamp("last_sent") == null ? null : rs.getTimestamp("last_sent").toInstant()));
    }

    /** True when this call wrote the row: false means it was already sent (same event, or same person once-only). */
    public boolean record(UUID me, String kind, UUID subject, String eventKey) {
        List<Long> ids = jdbc.query(S6_RECORD, new MapSqlParameterSource("me", me).addValue("kind", kind)
                .addValue("cand", subject, Types.OTHER).addValue("event_key", eventKey, Types.VARCHAR),
                (rs, i) -> rs.getLong(1));
        return !ids.isEmpty();
    }

    public record Joined(UUID viewer, UUID joined, LocalDateTime joinedAt, long mutual) {}

    /** S7, one keyset page. Start with {@code afterViewer = afterJoined = ZERO}. */
    public List<Joined> friendJoined(LocalDateTime since, LocalDateTime now, int min, UUID afterViewer, UUID afterJoined, int n) {
        return jdbc.query(S7_FRIEND_JOINED, new MapSqlParameterSource("since", since).addValue("now", now)
                .addValue("min", min).addValue("after_viewer", afterViewer).addValue("after_joined", afterJoined)
                .addValue("n", n), (rs, i) -> new Joined(rs.getObject("viewer_id", UUID.class),
                rs.getObject("joined_id", UUID.class), rs.getTimestamp("joined_at").toLocalDateTime(), rs.getLong("mutual")));
    }

    public record Audience(UUID userId, String timeZone, int quietStart, int quietEnd) {}

    /** S8, one keyset page. Start with {@code after = ZERO}. */
    public List<Audience> audience(String kind, UUID after, int n) {
        return jdbc.query(S8_AUDIENCE, new MapSqlParameterSource("kind", kind).addValue("after", after).addValue("n", n),
                (rs, i) -> new Audience(rs.getObject("user_id", UUID.class), rs.getString("time_zone"),
                        rs.getInt("quiet_start_hour"), rs.getInt("quiet_end_hour")));
    }

    /** The smallest UUID: the start of every keyset walk above. */
    public static final UUID ZERO = new UUID(0L, 0L);

    // ── stats job ───────────────────────────────────────────────────────────────────────────────────────────────

    public List<Counted> followerCounts(int min) {
        return jdbc.query(FOLLOWER_COUNTS, new MapSqlParameterSource("min", min),
                (rs, i) -> new Counted(rs.getObject("user_id", UUID.class), rs.getLong("followers")));
    }

    public void saveStats(UUID user, long followers, int posts30d, double engagement) {
        jdbc.update(UPSERT_STATS, new MapSqlParameterSource("user_id", user)
                .addValue("followers", (int) Math.min(Integer.MAX_VALUE, followers))
                .addValue("posts", posts30d).addValue("engagement", engagement));
    }

    public int dropStaleStats(Instant started) {
        return jdbc.update(DROP_STALE_STATS, new MapSqlParameterSource().addValue("started", Timestamp.from(started), Types.TIMESTAMP_WITH_TIMEZONE));
    }

    private static MapSqlParameterSource base(UUID me) {
        return new MapSqlParameterSource("me", me).addValue("now", Timestamp.valueOf(LocalDateTime.now()), Types.TIMESTAMP);
    }
}
