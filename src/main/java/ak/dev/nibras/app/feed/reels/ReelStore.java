package ak.dev.nibras.app.feed.reels;

import ak.dev.nibras.app.feed.config.FeedProperties;
import ak.dev.nibras.app.feed.core.ReelRanker;
import ak.dev.nibras.app.feed.core.TestPoolPolicy;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.*;

import static ak.dev.nibras.app.common.jdbc.Sql.uuids;

/**
 * Persistence of the Reels engine: the raw, idempotent watch log {@code reel_views} and the staged-ramp
 * state {@code reel_test_pools} (spec §14.6, §23). Raw events stay separate from the aggregated counters
 * the promotion gates read. All timestamps are explicit UTC values — the server's {@code LOCALTIMESTAMP}
 * default is never relied on.
 */
@Component
public class ReelStore {

    private final NamedParameterJdbcTemplate jdbc;
    private final FeedProperties props;

    public ReelStore(NamedParameterJdbcTemplate jdbc, FeedProperties props) {
        this.jdbc = jdbc;
        this.props = props;
    }

    // ── records ──────────────────────────────────────────────────────────────

    public record ViewRow(String eventId, UUID userId, UUID reelId, UUID creatorId, String sessionId, String batchId,
                          int watchMs, int durationMs, int loops, String exitReason, Boolean muted,
                          boolean qualified, boolean fastSkip, boolean completed, Instant at) { }

    public record PoolRow(UUID reelId, UUID creatorId, int stage, String durationBucket, String language,
                          Integer topicId, long impressions, long qualifiedViews, long completions, long shares,
                          long saves, long follows, long hides, long reports, long fastSkips, double completionLcb,
                          double shareRate, double hideRate, Instant enteredStageAt, Instant advancedAt,
                          String heldReason, Instant createdAt) {
        public boolean held() { return heldReason != null && !heldReason.isBlank(); }

        public TestPoolPolicy.Counters counters() {
            return new TestPoolPolicy.Counters(stage, impressions, qualifiedViews, completions, shares, saves,
                    follows, hides, reports);
        }
    }

    public record ViewAgg(double watchRatioSum, long replays) { }

    public record MediaInfo(int durationMs, String contentHash) { }

    /** Counter increments applied to one pool row. */
    public record Delta(long impressions, long qualifiedViews, long completions, long shares, long saves,
                        long follows, long hides, long reports, long fastSkips) {
        public static Delta none() { return new Delta(0, 0, 0, 0, 0, 0, 0, 0, 0); }
        public boolean isZero() { return impressions == 0 && qualifiedViews == 0 && completions == 0 && shares == 0
                && saves == 0 && follows == 0 && hides == 0 && reports == 0 && fastSkips == 0; }
    }

    // ── watch log ────────────────────────────────────────────────────────────

    /** @return true when the event is new; false = a replay of an event already stored (idempotent by event id) */
    public boolean insertView(ViewRow v) {
        return jdbc.update("""
                INSERT INTO reel_views (event_id, user_id, reel_id, creator_id, session_id, batch_id, watch_ms,
                    duration_ms, loops, exit_reason, muted, qualified, fast_skip, completed, created_at)
                VALUES (:e, :u, :r, :c, :s, :b, :w, :d, :l, :x, :m, :q, :f, :cmp, :at)
                ON CONFLICT (event_id) DO NOTHING
                """, new MapSqlParameterSource("e", v.eventId()).addValue("u", v.userId()).addValue("r", v.reelId())
                .addValue("c", v.creatorId()).addValue("s", v.sessionId()).addValue("b", v.batchId())
                .addValue("w", v.watchMs()).addValue("d", v.durationMs()).addValue("l", v.loops())
                .addValue("x", v.exitReason()).addValue("m", v.muted()).addValue("q", v.qualified())
                .addValue("f", v.fastSkip()).addValue("cmp", v.completed())
                .addValue("at", ReelDb.ts(v.at() == null ? Instant.now() : v.at()))) > 0;
    }

    /** Reels the viewer already watched inside the retention window — never repeated (§14.9). */
    public Set<UUID> recentlyWatched(UUID userId, int days) {
        return new HashSet<>(jdbc.queryForList("""
                SELECT DISTINCT reel_id FROM reel_views
                 WHERE user_id = :u AND created_at >= :since AND (qualified OR fast_skip OR watch_ms >= 500)
                 LIMIT 5000
                """, new MapSqlParameterSource("u", userId).addValue("since", ReelDb.ts(Instant.now().minus(Duration.ofDays(days)))),
                UUID.class));
    }

    /** Reels the viewer clearly liked watching (completed or replayed), newest first — seeds item-to-item retrieval. */
    public List<UUID> positiveReels(UUID userId, int limit) {
        return jdbc.queryForList("""
                SELECT reel_id FROM reel_views
                 WHERE user_id = :u AND created_at >= :since AND (completed OR loops > 0)
                 GROUP BY reel_id ORDER BY MAX(created_at) DESC LIMIT :lim
                """, new MapSqlParameterSource("u", userId).addValue("lim", limit)
                .addValue("since", ReelDb.ts(Instant.now().minus(Duration.ofDays(30)))), UUID.class);
    }

    public long viewCount(UUID userId) {
        Long n = jdbc.queryForObject("SELECT COUNT(*) FROM reel_views WHERE user_id = :u AND qualified",
                new MapSqlParameterSource("u", userId), Long.class);
        return n == null ? 0 : n;
    }

    /** Raw quick exits in the last {@code seconds} — a scrolling burst is not a verdict on one Reel (§14.4). */
    public int quickExitsSince(UUID userId, int watchBelowMs, int seconds) {
        Integer n = jdbc.queryForObject("""
                SELECT COUNT(*) FROM reel_views WHERE user_id = :u AND watch_ms < :ms AND created_at >= :since
                """, new MapSqlParameterSource("u", userId).addValue("ms", watchBelowMs)
                .addValue("since", ReelDb.ts(Instant.now().minusSeconds(seconds))), Integer.class);
        return n == null ? 0 : n;
    }

    /**
     * Minutes of unbroken Reels use ending now: consecutive views with gaps under 10 minutes (§14.10).
     * Computed from the watch log, so it holds across sessions and devices.
     */
    public int continuousMinutes(UUID userId) {
        List<Instant> times = jdbc.query("""
                SELECT created_at FROM reel_views WHERE user_id = :u AND created_at >= :since
                 ORDER BY created_at DESC LIMIT 600
                """, new MapSqlParameterSource("u", userId).addValue("since", ReelDb.ts(Instant.now().minus(Duration.ofHours(6)))),
                (rs, i) -> ReelDb.inst(rs, "created_at"));
        if (times.isEmpty()) return 0;
        Instant newest = times.get(0);
        if (Duration.between(newest, Instant.now()).toMinutes() >= 10) return 0;
        Instant oldest = newest;
        for (Instant t : times) {
            if (Duration.between(t, oldest).toMinutes() >= 10) break;
            oldest = t;
        }
        return (int) Duration.between(oldest, newest).toMinutes();
    }

    // ── per-reel aggregates ──────────────────────────────────────────────────

    public Map<UUID, ViewAgg> viewAggregates(Collection<UUID> reelIds) {
        if (reelIds == null || reelIds.isEmpty()) return Map.of();
        Map<UUID, ViewAgg> out = new HashMap<>();
        jdbc.query("""
                SELECT reel_id,
                       SUM(CASE WHEN qualified AND duration_ms > 0 THEN LEAST(1.0, watch_ms::float8 / duration_ms) ELSE 0 END) AS ratio_sum,
                       SUM(loops) AS replays
                  FROM reel_views WHERE reel_id = ANY(:ids) AND created_at >= :since GROUP BY reel_id
                """, new MapSqlParameterSource("ids", uuids(reelIds))
                .addValue("since", ReelDb.ts(Instant.now().minus(Duration.ofDays(30)))),
                rs -> { out.put(ReelDb.uuid(rs, "reel_id"), new ViewAgg(rs.getDouble("ratio_sum"), rs.getLong("replays"))); });
        return out;
    }

    /**
     * Completions per qualified view over the last 30 days, for the reels that have at least {@code minQualified} qualified
     * views (a smaller sample says nothing and is left out, so the feed keeps its prior for them). Feeds the "watched to the end"
     * term of the For You score.
     */
    public Map<UUID, Double> completionRates(Collection<UUID> reelIds, int minQualified) {
        if (reelIds == null || reelIds.isEmpty()) return Map.of();
        Map<UUID, Double> out = new HashMap<>();
        jdbc.query("""
                SELECT reel_id, COUNT(*) FILTER (WHERE qualified) AS q, COUNT(*) FILTER (WHERE qualified AND completed) AS c
                  FROM reel_views WHERE reel_id = ANY(:ids) AND created_at >= :since GROUP BY reel_id
                """, new MapSqlParameterSource("ids", uuids(reelIds))
                .addValue("since", ReelDb.ts(Instant.now().minus(Duration.ofDays(30)))),
                rs -> {
                    long q = rs.getLong("q");
                    if (q >= Math.max(1, minQualified)) out.put(ReelDb.uuid(rs, "reel_id"), Math.min(1.0, (double) rs.getLong("c") / q));
                });
        return out;
    }

    /** Duration and content hash of media assets (first video of a Reel). The hash is the near-duplicate key. */
    public Map<UUID, MediaInfo> mediaInfo(Collection<UUID> mediaIds) {
        if (mediaIds == null || mediaIds.isEmpty()) return Map.of();
        Map<UUID, MediaInfo> out = new HashMap<>();
        jdbc.query("SELECT id, duration_ms, content_hash FROM media_assets WHERE id = ANY(:ids)",
                new MapSqlParameterSource("ids", uuids(mediaIds)),
                rs -> { out.put(ReelDb.uuid(rs, "id"), new MediaInfo(rs.getInt("duration_ms"), rs.getString("content_hash"))); });
        return out;
    }

    public Instant accountCreatedAt(UUID userId) {
        List<Instant> l = jdbc.query("SELECT created_at FROM users WHERE id = :u",
                new MapSqlParameterSource("u", userId), (rs, i) -> ReelDb.inst(rs, "created_at"));
        return l.isEmpty() ? null : l.get(0);
    }

    /** Share of this Reel's views that came from accounts younger than 24 h at the time (integrity check, §14.6 stage 3). */
    public double[] youngAccountShare(UUID reelId) {
        double[] out = {0, 0};
        jdbc.query("""
                SELECT COUNT(*) AS n,
                       COUNT(*) FILTER (WHERE u.created_at > v.created_at - INTERVAL '24 hours') AS young
                  FROM reel_views v JOIN users u ON u.id = v.user_id WHERE v.reel_id = :r AND v.qualified
                """, new MapSqlParameterSource("r", reelId), rs -> { out[0] = rs.getDouble("n"); out[1] = rs.getDouble("young"); });
        return out;
    }

    /** The largest number of qualified views a single account contributed (coordination hint). */
    public long maxViewsByOneAccount(UUID reelId) {
        Long n = jdbc.queryForObject("""
                SELECT COALESCE(MAX(c), 0) FROM (SELECT COUNT(*) AS c FROM reel_views WHERE reel_id = :r AND qualified GROUP BY user_id) t
                """, new MapSqlParameterSource("r", reelId), Long.class);
        return n == null ? 0 : n;
    }

    // ── cohort baseline ──────────────────────────────────────────────────────

    /**
     * Baseline of a cohort — Reels of the same duration bucket, language and topic (§14.6): "judge a niche
     * Reel against its own cohort, not global averages". Shrunk toward the global default until the cohort
     * has enough samples ({@link TestPoolPolicy#cohortBaseline}).
     */
    public ReelRanker.Baseline cohortBaseline(String bucket, String language, Integer topicId) {
        // A cohort baseline is a 30-day aggregate: it moves slowly, and a feed request used to run the two aggregate
        // statements for EVERY candidate Reel in a test pool (7x per For You page). A short per-instance cache is
        // invisible to ranking (a few seconds of staleness in a 30-day average) and removes the repeats.
        String key = bucket + "|" + language + "|" + topicId;
        long now = System.currentTimeMillis();
        CachedBaseline hit = BASELINES.get(key);
        if (hit != null && now - hit.at < BASELINE_TTL_MS) return hit.value;
        ReelRanker.Baseline fresh = loadCohortBaseline(bucket, language, topicId);
        if (BASELINES.size() > 500) BASELINES.clear();
        BASELINES.put(key, new CachedBaseline(fresh, now));
        return fresh;
    }

    private static final long BASELINE_TTL_MS = 30_000;
    private static final java.util.concurrent.ConcurrentHashMap<String, CachedBaseline> BASELINES = new java.util.concurrent.ConcurrentHashMap<>();
    private record CachedBaseline(ReelRanker.Baseline value, long at) { }

    private ReelRanker.Baseline loadCohortBaseline(String bucket, String language, Integer topicId) {
        FeedProperties.Reels r = props.getReels();
        long[] t = new long[6];
        double[] ratio = {0};
        var p = new MapSqlParameterSource("b", bucket).addValue("l", language).addValue("t", topicId);
        jdbc.query("""
                SELECT COALESCE(SUM(qualified_views),0) AS qv, COALESCE(SUM(completions),0) AS cmp,
                       COALESCE(SUM(qualified_impressions),0) AS imp, COALESCE(SUM(shares),0) AS sh,
                       COALESCE(SUM(saves),0) AS sv, COALESCE(SUM(follows),0) AS fo
                  FROM reel_test_pools
                 WHERE duration_bucket IS NOT DISTINCT FROM :b AND language IS NOT DISTINCT FROM :l
                   AND topic_id IS NOT DISTINCT FROM CAST(:t AS integer)
                """, p, rs -> {
            t[0] = rs.getLong("qv"); t[1] = rs.getLong("cmp"); t[2] = rs.getLong("imp");
            t[3] = rs.getLong("sh"); t[4] = rs.getLong("sv"); t[5] = rs.getLong("fo");
        });
        jdbc.query("""
                SELECT COALESCE(SUM(LEAST(1.0, v.watch_ms::float8 / NULLIF(v.duration_ms, 0))), 0) AS s
                  FROM reel_views v JOIN reel_test_pools t ON t.reel_id = v.reel_id
                 WHERE v.qualified AND v.created_at >= :since
                   AND t.duration_bucket IS NOT DISTINCT FROM :b AND t.language IS NOT DISTINCT FROM :l
                   AND t.topic_id IS NOT DISTINCT FROM CAST(:t AS integer)
                """, p.addValue("since", ReelDb.ts(Instant.now().minus(Duration.ofDays(30)))),
                rs -> { ratio[0] = rs.getDouble("s"); });
        return TestPoolPolicy.cohortBaseline(t[0], t[1], t[2], t[3], t[4], t[5], ratio[0], r);
    }

    // ── test pools ───────────────────────────────────────────────────────────

    public Map<UUID, PoolRow> pools(Collection<UUID> reelIds) {
        if (reelIds == null || reelIds.isEmpty()) return Map.of();
        Map<UUID, PoolRow> out = new HashMap<>();
        jdbc.query("SELECT * FROM reel_test_pools WHERE reel_id = ANY(:ids)",
                new MapSqlParameterSource("ids", uuids(reelIds)), rs -> { PoolRow p = map(rs); out.put(p.reelId(), p); });
        return out;
    }

    public Optional<PoolRow> pool(UUID reelId) {
        return Optional.ofNullable(pools(List.of(reelId)).get(reelId));
    }

    /** @return true when the Reel was newly enrolled (stage 1 = it passed the automated safety stage 0) */
    public boolean enroll(UUID reelId, UUID creatorId, String bucket, String language, Integer topicId, Instant at) {
        return jdbc.update("""
                INSERT INTO reel_test_pools (reel_id, creator_id, stage, duration_bucket, language, topic_id,
                    entered_stage_at, created_at)
                VALUES (:r, :c, 1, :b, :l, :t, :at, :at) ON CONFLICT (reel_id) DO NOTHING
                """, new MapSqlParameterSource("r", reelId).addValue("c", creatorId).addValue("b", bucket)
                .addValue("l", language).addValue("t", topicId).addValue("at", ReelDb.ts(at))) > 0;
    }

    public void bump(UUID reelId, Delta d) {
        if (d == null || d.isZero()) return;
        jdbc.update("""
                UPDATE reel_test_pools SET qualified_impressions = qualified_impressions + :imp,
                    qualified_views = qualified_views + :qv, completions = completions + :cmp,
                    shares = shares + :sh, saves = saves + :sv, follows = follows + :fo, hides = hides + :hi,
                    reports = reports + :rp, fast_skips = fast_skips + :fs
                 WHERE reel_id = :r
                """, new MapSqlParameterSource("r", reelId).addValue("imp", d.impressions()).addValue("qv", d.qualifiedViews())
                .addValue("cmp", d.completions()).addValue("sh", d.shares()).addValue("sv", d.saves())
                .addValue("fo", d.follows()).addValue("hi", d.hides()).addValue("rp", d.reports()).addValue("fs", d.fastSkips()));
    }

    public void saveRates(UUID reelId, double completionLcb, double shareRate, double hideRate) {
        jdbc.update("UPDATE reel_test_pools SET completion_lcb = :c, share_rate = :s, hide_rate = :h WHERE reel_id = :r",
                new MapSqlParameterSource("r", reelId).addValue("c", completionLcb).addValue("s", shareRate).addValue("h", hideRate));
    }

    public void advance(UUID reelId, int stage, Instant at) {
        jdbc.update("UPDATE reel_test_pools SET stage = :s, advanced_at = :at, entered_stage_at = :at, held_reason = NULL WHERE reel_id = :r",
                new MapSqlParameterSource("r", reelId).addValue("s", stage).addValue("at", ReelDb.ts(at)));
    }

    public void hold(UUID reelId, String reason) {
        jdbc.update("UPDATE reel_test_pools SET held_reason = :h WHERE reel_id = :r",
                new MapSqlParameterSource("r", reelId).addValue("h", reason));
    }

    public void release(UUID reelId) {
        jdbc.update("UPDATE reel_test_pools SET held_reason = NULL, entered_stage_at = :at WHERE reel_id = :r",
                new MapSqlParameterSource("r", reelId).addValue("at", ReelDb.ts(Instant.now())));
    }

    /** Pools the scheduler evaluates: not held, in the ramp or monitored at the top. */
    public List<PoolRow> activePools(int limit) {
        return jdbc.query("SELECT * FROM reel_test_pools WHERE held_reason IS NULL AND stage BETWEEN 1 AND 4 ORDER BY entered_stage_at LIMIT :l",
                new MapSqlParameterSource("l", limit), (rs, i) -> map(rs));
    }

    public List<PoolRow> list(Integer stage, Boolean held, int limit) {
        StringBuilder sql = new StringBuilder("SELECT * FROM reel_test_pools WHERE 1=1");
        var p = new MapSqlParameterSource("l", limit);
        if (stage != null) { sql.append(" AND stage = :s"); p.addValue("s", stage); }
        if (held != null) sql.append(held ? " AND held_reason IS NOT NULL" : " AND held_reason IS NULL");
        sql.append(" ORDER BY created_at DESC LIMIT :l");
        return jdbc.query(sql.toString(), p, (rs, i) -> map(rs));
    }

    /**
     * Exploration pool (§14.3): Reels in stages 1–3 that are not held. Stage-1 slots per creator per day are
     * capped (§14.6): only a creator's first {@code perCreatorPerDay} Reels of a day take test slots.
     */
    public List<PoolRow> explorationPool(int limit, int perCreatorPerDay) {
        return jdbc.query("""
                SELECT * FROM (
                    SELECT t.*, ROW_NUMBER() OVER (PARTITION BY t.creator_id, DATE(t.created_at) ORDER BY t.created_at) AS slot
                      FROM reel_test_pools t WHERE t.held_reason IS NULL AND t.stage BETWEEN 1 AND 3
                ) x WHERE slot <= :cap ORDER BY created_at DESC LIMIT :l
                """, new MapSqlParameterSource("l", limit).addValue("cap", perCreatorPerDay), (rs, i) -> map(rs));
    }

    public int creatorSlotsToday(UUID creatorId) {
        Integer n = jdbc.queryForObject("""
                SELECT COUNT(*) FROM reel_test_pools WHERE creator_id = :c AND created_at >= :since
                """, new MapSqlParameterSource("c", creatorId).addValue("since",
                ReelDb.ts(Instant.now().atZone(ZoneOffset.UTC).toLocalDate().atStartOfDay().toInstant(ZoneOffset.UTC))), Integer.class);
        return n == null ? 0 : n;
    }

    private static PoolRow map(ResultSet rs) throws SQLException {
        return new PoolRow(ReelDb.uuid(rs, "reel_id"), ReelDb.uuid(rs, "creator_id"), rs.getInt("stage"),
                rs.getString("duration_bucket"), rs.getString("language"), ReelDb.integer(rs, "topic_id"),
                rs.getLong("qualified_impressions"), rs.getLong("qualified_views"), rs.getLong("completions"),
                rs.getLong("shares"), rs.getLong("saves"), rs.getLong("follows"), rs.getLong("hides"),
                rs.getLong("reports"), rs.getLong("fast_skips"), rs.getDouble("completion_lcb"),
                rs.getDouble("share_rate"), rs.getDouble("hide_rate"), ReelDb.inst(rs, "entered_stage_at"),
                ReelDb.inst(rs, "advanced_at"), rs.getString("held_reason"), ReelDb.inst(rs, "created_at"));
    }

}
