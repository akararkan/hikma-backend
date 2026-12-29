package ak.dev.nibras.app.user.privacy;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;

/** JDBC access for {@code user_account_privacy} and {@code follow_requests} (migration 024). */
@Repository
public class AccountPrivacyStore {

    /** A user's stored settings; absent row = PUBLIC with the configured auto-approve default. */
    public record Settings(boolean isPrivate, boolean autoApproveOnPublic) { }

    /** One pending request, joined with what a list row shows about the requester (or target, for "sent"). */
    public record RequestRow(UUID userId, String username, String displayName, String avatarUrl,
                             boolean verified, Instant requestedAt) { }

    private final NamedParameterJdbcTemplate jdbc;

    public AccountPrivacyStore(NamedParameterJdbcTemplate jdbc) { this.jdbc = jdbc; }

    // ── settings ──────────────────────────────────────────────────────────────

    public Optional<Settings> settings(UUID userId) {
        List<Settings> rows = jdbc.query("""
                SELECT is_private, auto_approve_on_public FROM user_account_privacy WHERE user_id = :u
                """, new MapSqlParameterSource("u", userId),
                (rs, i) -> new Settings(rs.getBoolean(1), rs.getBoolean(2)));
        return rows.stream().findFirst();
    }

    public void upsert(UUID userId, boolean isPrivate, boolean autoApproveOnPublic) {
        jdbc.update("""
                INSERT INTO user_account_privacy (user_id, is_private, auto_approve_on_public, updated_at)
                VALUES (:u, :p, :a, now())
                ON CONFLICT (user_id) DO UPDATE SET is_private = EXCLUDED.is_private,
                       auto_approve_on_public = EXCLUDED.auto_approve_on_public, updated_at = now()
                """, new MapSqlParameterSource("u", userId).addValue("p", isPrivate).addValue("a", autoApproveOnPublic));
    }

    public Set<UUID> privateAmong(Collection<UUID> ids) {
        if (ids == null || ids.isEmpty()) return Set.of();
        return new HashSet<>(jdbc.queryForList("""
                SELECT user_id FROM user_account_privacy WHERE is_private AND user_id = ANY(:ids)
                """, new MapSqlParameterSource("ids", arr(ids)), UUID.class));
    }

    public long privateCount() {
        Long n = jdbc.queryForObject("SELECT count(*) FROM user_account_privacy WHERE is_private",
                new MapSqlParameterSource(), Long.class);
        return n == null ? 0 : n;
    }

    // ── follow edges (read-only; user_follows is owned by the user module) ──

    /** Of {@code ids}, the people {@code viewer} follows. */
    public Set<UUID> followedAmong(UUID viewer, Collection<UUID> ids) {
        if (viewer == null || ids == null || ids.isEmpty()) return Set.of();
        return new HashSet<>(jdbc.queryForList("""
                SELECT following_id FROM user_follows WHERE follower_id = :v AND following_id = ANY(:ids)
                """, new MapSqlParameterSource("v", viewer).addValue("ids", arr(ids)), UUID.class));
    }

    /** Of {@code ids}, the people who follow {@code viewer}. */
    public Set<UUID> followersAmong(UUID viewer, Collection<UUID> ids) {
        if (viewer == null || ids == null || ids.isEmpty()) return Set.of();
        return new HashSet<>(jdbc.queryForList("""
                SELECT follower_id FROM user_follows WHERE following_id = :v AND follower_id = ANY(:ids)
                """, new MapSqlParameterSource("v", viewer).addValue("ids", arr(ids)), UUID.class));
    }

    // ── requests ──────────────────────────────────────────────────────────────

    /** @return true when a new request row was created (false = it already existed). */
    public boolean insertRequest(UUID requester, UUID target) {
        return jdbc.update("""
                INSERT INTO follow_requests (requester_id, target_id) VALUES (:r, :t) ON CONFLICT DO NOTHING
                """, new MapSqlParameterSource("r", requester).addValue("t", target)) > 0;
    }

    public boolean deleteRequest(UUID requester, UUID target) {
        return jdbc.update("DELETE FROM follow_requests WHERE requester_id = :r AND target_id = :t",
                new MapSqlParameterSource("r", requester).addValue("t", target)) > 0;
    }

    public boolean requestExists(UUID requester, UUID target) {
        Boolean b = jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM follow_requests WHERE requester_id = :r AND target_id = :t)
                """, new MapSqlParameterSource("r", requester).addValue("t", target), Boolean.class);
        return Boolean.TRUE.equals(b);
    }

    /** Of {@code targets}, those {@code requester} has a pending request to. */
    public Set<UUID> requestedAmong(UUID requester, Collection<UUID> targets) {
        if (requester == null || targets == null || targets.isEmpty()) return Set.of();
        return new HashSet<>(jdbc.queryForList("""
                SELECT target_id FROM follow_requests WHERE requester_id = :r AND target_id = ANY(:ids)
                """, new MapSqlParameterSource("r", requester).addValue("ids", arr(targets)), UUID.class));
    }

    /** Pending requests TO {@code target} from live accounts. */
    public long incomingCount(UUID target) {
        Long n = jdbc.queryForObject("""
                SELECT count(*) FROM follow_requests f JOIN users u ON u.id = f.requester_id
                 WHERE f.target_id = :t AND u.deleted_at IS NULL AND u.is_enabled
                   AND (u.suspended_until IS NULL OR u.suspended_until <= now())
                """, new MapSqlParameterSource("t", target), Long.class);
        return n == null ? 0 : n;
    }

    public long outgoingCount(UUID requester) {
        Long n = jdbc.queryForObject("SELECT count(*) FROM follow_requests WHERE requester_id = :r",
                new MapSqlParameterSource("r", requester), Long.class);
        return n == null ? 0 : n;
    }

    /** Incoming page, newest first, live requesters only. */
    public List<RequestRow> incoming(UUID target, int offset, int limit) {
        return page("f.requester_id", "f.target_id = :me", target, offset, limit, true);
    }

    /** Outgoing page (my pending requests), newest first. */
    public List<RequestRow> outgoing(UUID requester, int offset, int limit) {
        return page("f.target_id", "f.requester_id = :me", requester, offset, limit, false);
    }

    private List<RequestRow> page(String otherCol, String where, UUID me, int offset, int limit, boolean liveOnly) {
        String live = liveOnly ? """
                 AND u.deleted_at IS NULL AND u.is_enabled
                 AND (u.suspended_until IS NULL OR u.suspended_until <= now())
                """ : "";
        return jdbc.query("""
                SELECT u.id, u.username,
                       COALESCE(NULLIF(p.display_name, ''), TRIM(u.fname || ' ' || u.lname)) AS display_name,
                       COALESCE(p.avatar_thumb_url, p.avatar_url) AS avatar,
                       EXISTS (SELECT 1 FROM scholar_verifications v WHERE v.user_id = u.id AND v.status = 'APPROVED') AS verified,
                       f.created_at
                  FROM follow_requests f
                  JOIN users u ON u.id = %s
                  LEFT JOIN user_profiles p ON p.user_id = u.id
                 WHERE %s %s
                 ORDER BY f.created_at DESC, u.id
                 OFFSET :off LIMIT :lim
                """.formatted(otherCol, where, live),
                new MapSqlParameterSource("me", me).addValue("off", Math.max(0, offset)).addValue("lim", Math.max(1, limit)),
                (rs, i) -> {
                    Timestamp ts = rs.getTimestamp("created_at");
                    return new RequestRow(rs.getObject("id", UUID.class), rs.getString("username"),
                            rs.getString("display_name"), rs.getString("avatar"), rs.getBoolean("verified"),
                            ts == null ? null : ts.toInstant());
                });
    }

    /** Every pending requester of {@code target} (for approve-all and the switch to public). */
    public List<UUID> allIncoming(UUID target) {
        return jdbc.queryForList("SELECT requester_id FROM follow_requests WHERE target_id = :t ORDER BY created_at",
                new MapSqlParameterSource("t", target), UUID.class);
    }

    /** Requests {@code requester} created since {@code since} (rate limit). */
    public int createdSince(UUID requester, Instant since) {
        Integer n = jdbc.queryForObject("""
                SELECT count(*) FROM follow_requests WHERE requester_id = :r AND created_at >= :s
                """, new MapSqlParameterSource("r", requester).addValue("s", Timestamp.from(since)), Integer.class);
        return n == null ? 0 : n;
    }

    /** Both directions (blocks). */
    public int deleteBetween(UUID a, UUID b) {
        return jdbc.update("""
                DELETE FROM follow_requests
                 WHERE (requester_id = :a AND target_id = :b) OR (requester_id = :b AND target_id = :a)
                """, new MapSqlParameterSource("a", a).addValue("b", b));
    }

    /** Every request to or from a user, and their settings row (account erasure). */
    public int eraseUser(UUID userId) {
        MapSqlParameterSource p = new MapSqlParameterSource("u", userId);
        int n = jdbc.update("DELETE FROM follow_requests WHERE requester_id = :u OR target_id = :u", p);
        n += jdbc.update("DELETE FROM user_account_privacy WHERE user_id = :u", p);
        return n;
    }

    /** Requests older than {@code before} (TTL sweeper). */
    public int purgeOlderThan(Instant before) {
        return jdbc.update("DELETE FROM follow_requests WHERE created_at < :b",
                new MapSqlParameterSource("b", Timestamp.from(before)));
    }

    private static UUID[] arr(Collection<UUID> ids) {
        return ids.stream().filter(Objects::nonNull).distinct().toArray(UUID[]::new);
    }
}
