package ak.dev.nibras.app.feed.reels.viewer;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

import java.sql.Array;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static ak.dev.nibras.app.common.jdbc.Sql.uuids;

/**
 * PostgreSQL side of the Reels viewer: {@code reel_meta}, {@code reel_reposts} and {@code user_handle_history}
 * (migration 022). Every write is idempotent.
 */
@Component
public class ReelMetaStore {

    /** Guest mode: tells the CDN and the guest projection that this changed (fire-and-forget, never throws). */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private ak.dev.nibras.app.guest.events.GuestVisibilityChangedPublisher guestPurge;


    public record Meta(UUID reelId, UUID authorId, Instant publishedAt, Instant editedAt, UUID soundId, String coverUrl,
                       boolean hideLikeCounts, String commentsPolicy, boolean shareAllowed, boolean remixAllowed,
                       List<String> restrictedWords, UUID pinnedCommentId, Instant pinnedAt, Instant archivedAt,
                       boolean downloadAllowed, UUID remixOfReelId, UUID remixOfAuthorId) {
        /** v1 arity (before migration 023): no download permission, not a remix. */
        public Meta(UUID reelId, UUID authorId, Instant publishedAt, Instant editedAt, UUID soundId, String coverUrl,
                    boolean hideLikeCounts, String commentsPolicy, boolean shareAllowed, boolean remixAllowed,
                    List<String> restrictedWords, UUID pinnedCommentId, Instant pinnedAt, Instant archivedAt) {
            this(reelId, authorId, publishedAt, editedAt, soundId, coverUrl, hideLikeCounts, commentsPolicy, shareAllowed,
                    remixAllowed, restrictedWords, pinnedCommentId, pinnedAt, archivedAt, false, null, null);
        }
        public static Meta defaults(UUID reelId, UUID authorId) {
            return new Meta(reelId, authorId, null, null, null, null, false, "EVERYONE", true, false, List.of(),
                    null, null, null);
        }
        public boolean commentsOff() { return "OFF".equalsIgnoreCase(commentsPolicy); }
        public boolean archived() { return archivedAt != null; }
    }

    public record RepostRow(UUID reelId, UUID userId, UUID authorId, Instant createdAt) { }

    private final NamedParameterJdbcTemplate jdbc;

    public ReelMetaStore(NamedParameterJdbcTemplate jdbc) { this.jdbc = jdbc; }

    // ── meta ──────────────────────────────────────────────────────────────

    public Map<UUID, Meta> bulk(Collection<UUID> reelIds) {
        if (reelIds == null || reelIds.isEmpty()) return Map.of();
        Map<UUID, Meta> out = new HashMap<>();
        jdbc.query("SELECT * FROM reel_meta WHERE reel_id = ANY(:ids)",
                new MapSqlParameterSource("ids", uuids(reelIds)), rs -> { Meta m = map(rs); out.put(m.reelId(), m); });
        return out;
    }

    public Optional<Meta> one(UUID reelId) {
        return Optional.ofNullable(bulk(List.of(reelId)).get(reelId));
    }

    /**
     * Stamps the first moment the reel became visible to others. Never moves an existing value: editing a caption
     * or re-publishing after an edit keeps the original publish time (spec §4.1).
     */
    public void markPublished(UUID reelId, UUID authorId, Instant at) {
        jdbc.update("""
                INSERT INTO reel_meta (reel_id, author_id, published_at, download_allowed, remix_allowed) VALUES (:r, :a, :t, COALESCE((SELECT allow_download FROM reel_creator_settings WHERE user_id = :a), false), COALESCE((SELECT allow_remix FROM reel_creator_settings WHERE user_id = :a), false))
                ON CONFLICT (reel_id) DO UPDATE SET published_at = COALESCE(reel_meta.published_at, EXCLUDED.published_at)
                """, new MapSqlParameterSource().addValue("r", reelId).addValue("a", authorId).addValue("t", ts(at)));
    }

    /** Lazy backfill for reels published before the viewer existed: their publish time is their creation time. */
    public void backfillPublished(Map<UUID, UUID> authorOf, Map<UUID, Instant> createdAt) {
        for (Map.Entry<UUID, UUID> e : authorOf.entrySet()) {
            Instant at = createdAt.get(e.getKey());
            if (at != null) markPublished(e.getKey(), e.getValue(), at);
        }
    }

    public void recordSound(UUID reelId, UUID authorId, UUID soundId) {
        if (soundId == null) return;
        jdbc.update("""
                INSERT INTO reel_meta (reel_id, author_id, sound_id, download_allowed, remix_allowed) VALUES (:r, :a, :s, COALESCE((SELECT allow_download FROM reel_creator_settings WHERE user_id = :a), false), COALESCE((SELECT allow_remix FROM reel_creator_settings WHERE user_id = :a), false))
                ON CONFLICT (reel_id) DO UPDATE SET sound_id = EXCLUDED.sound_id
                """, new MapSqlParameterSource().addValue("r", reelId).addValue("a", authorId).addValue("s", soundId));
    }

    /** Sound backfill: links a reel to its sound only when none is recorded yet (never overwrites). */
    public boolean recordSoundIfMissing(UUID reelId, UUID authorId, UUID soundId) {
        if (soundId == null) return false;
        ensure(reelId, authorId);
        return jdbc.update("UPDATE reel_meta SET sound_id = :s, updated_at = now() WHERE reel_id = :r AND sound_id IS NULL",
                new MapSqlParameterSource().addValue("r", reelId).addValue("s", soundId)) > 0;
    }

    public void ensure(UUID reelId, UUID authorId) {
        jdbc.update("INSERT INTO reel_meta (reel_id, author_id, download_allowed, remix_allowed) VALUES (:r, :a, COALESCE((SELECT allow_download FROM reel_creator_settings WHERE user_id = :a), false), COALESCE((SELECT allow_remix FROM reel_creator_settings WHERE user_id = :a), false)) ON CONFLICT (reel_id) DO NOTHING",
                new MapSqlParameterSource().addValue("r", reelId).addValue("a", authorId));
    }

    public void markEdited(UUID reelId, UUID authorId, Instant at) {
        ensure(reelId, authorId);
        jdbc.update("UPDATE reel_meta SET edited_at = :t, updated_at = now() WHERE reel_id = :r",
                new MapSqlParameterSource().addValue("r", reelId).addValue("t", ts(at)));
    }

    public void updateSettings(UUID reelId, UUID authorId, String coverUrl, Boolean hideLikeCounts, String commentsPolicy,
                               Boolean shareAllowed, Boolean remixAllowed, List<String> restrictedWords) {
        updateSettings(reelId, authorId, coverUrl, hideLikeCounts, commentsPolicy, shareAllowed, remixAllowed, null, restrictedWords);
    }

    public void updateSettings(UUID reelId, UUID authorId, String coverUrl, Boolean hideLikeCounts, String commentsPolicy,
                               Boolean shareAllowed, Boolean remixAllowed, Boolean downloadAllowed, List<String> restrictedWords) {
        ensure(reelId, authorId);
        if (downloadAllowed != null) {
            jdbc.update("UPDATE reel_meta SET download_allowed = :d, updated_at = now() WHERE reel_id = :r",
                    new MapSqlParameterSource().addValue("r", reelId).addValue("d", downloadAllowed));
        }
        jdbc.update("""
                UPDATE reel_meta SET
                  cover_url        = COALESCE(:cover, cover_url),
                  hide_like_counts = COALESCE(:hide, hide_like_counts),
                  comments_policy  = COALESCE(:cp, comments_policy),
                  share_allowed    = COALESCE(:share, share_allowed),
                  remix_allowed    = COALESCE(:remix, remix_allowed),
                  restricted_words = COALESCE(CAST(:words AS text[]), restricted_words),
                  updated_at       = now()
                 WHERE reel_id = :r
                """, new MapSqlParameterSource().addValue("r", reelId).addValue("cover", coverUrl)
                .addValue("hide", hideLikeCounts).addValue("cp", commentsPolicy).addValue("share", shareAllowed)
                .addValue("remix", remixAllowed)
                .addValue("words", restrictedWords == null ? null : restrictedWords.toArray(new String[0])));
    }

    public void setPinnedComment(UUID reelId, UUID authorId, UUID commentId) {
        ensure(reelId, authorId);
        jdbc.update("UPDATE reel_meta SET pinned_comment_id = :c, updated_at = now() WHERE reel_id = :r",
                new MapSqlParameterSource().addValue("r", reelId).addValue("c", commentId));
    }

    public void setPinned(UUID reelId, UUID authorId, boolean pinned) {
        ensure(reelId, authorId);
        jdbc.update("UPDATE reel_meta SET pinned_at = " + (pinned ? "COALESCE(pinned_at, now())" : "NULL")
                + ", updated_at = now() WHERE reel_id = :r", new MapSqlParameterSource("r", reelId));
        ak.dev.nibras.app.guest.events.GuestPurge.post(guestPurge, reelId);
    }

    public int pinnedCount(UUID authorId) {
        Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM reel_meta WHERE author_id = :a AND pinned_at IS NOT NULL",
                new MapSqlParameterSource("a", authorId), Integer.class);
        return n == null ? 0 : n;
    }

    public List<UUID> pinnedOf(UUID authorId) {
        return jdbc.query("SELECT reel_id FROM reel_meta WHERE author_id = :a AND pinned_at IS NOT NULL AND archived_at IS NULL ORDER BY pinned_at DESC",
                new MapSqlParameterSource("a", authorId), (rs, i) -> rs.getObject(1, UUID.class));
    }

    public void setArchived(UUID reelId, UUID authorId, boolean archived) {
        ensure(reelId, authorId);
        jdbc.update("UPDATE reel_meta SET archived_at = " + (archived ? "COALESCE(archived_at, now())" : "NULL")
                + ", updated_at = now() WHERE reel_id = :r", new MapSqlParameterSource("r", reelId));
        ak.dev.nibras.app.guest.events.GuestPurge.post(guestPurge, reelId);
    }

    public Set<UUID> archivedAmong(Collection<UUID> reelIds) {
        if (reelIds == null || reelIds.isEmpty()) return Set.of();
        return Set.copyOf(jdbc.query("SELECT reel_id FROM reel_meta WHERE reel_id = ANY(:ids) AND archived_at IS NOT NULL",
                new MapSqlParameterSource("ids", uuids(reelIds)), (rs, i) -> rs.getObject(1, UUID.class)));
    }

    public void delete(UUID reelId) {
        MapSqlParameterSource p = new MapSqlParameterSource("r", reelId);
        jdbc.update("DELETE FROM reel_reposts WHERE reel_id = :r", p);
        jdbc.update("DELETE FROM reel_meta WHERE reel_id = :r", p);
    }

    /** A remix reel's attribution (set once, when the remix reel is created). */
    public void setRemixOf(UUID reelId, UUID authorId, UUID sourceReelId, UUID sourceAuthorId) {
        ensure(reelId, authorId);
        jdbc.update("UPDATE reel_meta SET remix_of_reel_id = :s, remix_of_author_id = :sa, updated_at = now() WHERE reel_id = :r",
                new MapSqlParameterSource().addValue("r", reelId).addValue("s", sourceReelId).addValue("sa", sourceAuthorId));
    }

    // ── creator defaults (migration 023) ────────────────────────────────

    public record CreatorSettings(boolean allowDownload, boolean allowRemix) {
        public static CreatorSettings defaults() { return new CreatorSettings(false, false); }
    }

    public CreatorSettings creatorSettings(UUID userId) {
        List<CreatorSettings> r = jdbc.query("SELECT allow_download, allow_remix FROM reel_creator_settings WHERE user_id = :u",
                new MapSqlParameterSource("u", userId), (rs, i) -> new CreatorSettings(rs.getBoolean(1), rs.getBoolean(2)));
        return r.isEmpty() ? CreatorSettings.defaults() : r.get(0);
    }

    /** Defaults for reels created from now on; existing reels keep their own setting. */
    public CreatorSettings saveCreatorSettings(UUID userId, Boolean allowDownload, Boolean allowRemix) {
        jdbc.update("""
                INSERT INTO reel_creator_settings (user_id, allow_download, allow_remix)
                VALUES (:u, COALESCE(:d, false), COALESCE(:x, false))
                ON CONFLICT (user_id) DO UPDATE SET
                  allow_download = COALESCE(:d, reel_creator_settings.allow_download),
                  allow_remix    = COALESCE(:x, reel_creator_settings.allow_remix),
                  updated_at     = now()
                """, new MapSqlParameterSource().addValue("u", userId).addValue("d", allowDownload).addValue("x", allowRemix));
        return creatorSettings(userId);
    }

    // ── reposts ──────────────────────────────────────────────────────────

    /** @return true when this call created the repost (idempotent: a repeat is a no-op). */
    public boolean repost(UUID reelId, UUID userId, UUID authorId) {
        return jdbc.update("""
                INSERT INTO reel_reposts (reel_id, user_id, author_id) VALUES (:r, :u, :a) ON CONFLICT DO NOTHING
                """, new MapSqlParameterSource().addValue("r", reelId).addValue("u", userId).addValue("a", authorId)) > 0;
    }

    public boolean unrepost(UUID reelId, UUID userId) {
        return jdbc.update("DELETE FROM reel_reposts WHERE reel_id = :r AND user_id = :u",
                new MapSqlParameterSource().addValue("r", reelId).addValue("u", userId)) > 0;
    }

    public Map<UUID, Long> repostCounts(Collection<UUID> reelIds) {
        if (reelIds == null || reelIds.isEmpty()) return Map.of();
        Map<UUID, Long> out = new HashMap<>();
        jdbc.query("SELECT reel_id, COUNT(*) AS n FROM reel_reposts WHERE reel_id = ANY(:ids) GROUP BY reel_id",
                new MapSqlParameterSource("ids", uuids(reelIds)), rs -> { out.put(rs.getObject("reel_id", UUID.class), rs.getLong("n")); });
        return out;
    }

    public Set<UUID> repostedBy(UUID userId, Collection<UUID> reelIds) {
        if (userId == null || reelIds == null || reelIds.isEmpty()) return Set.of();
        return Set.copyOf(jdbc.query("SELECT reel_id FROM reel_reposts WHERE user_id = :u AND reel_id = ANY(:ids)",
                new MapSqlParameterSource().addValue("u", userId).addValue("ids", uuids(reelIds)),
                (rs, i) -> rs.getObject(1, UUID.class)));
    }

    /** The most recent repost of each reel by someone the viewer follows (the "Reposted by" line). */
    public Map<UUID, RepostRow> latestRepostByAny(Collection<UUID> reelIds, Collection<UUID> byUsers) {
        if (reelIds == null || reelIds.isEmpty() || byUsers == null || byUsers.isEmpty()) return Map.of();
        Map<UUID, RepostRow> out = new HashMap<>();
        jdbc.query("""
                SELECT DISTINCT ON (reel_id) reel_id, user_id, author_id, created_at FROM reel_reposts
                 WHERE reel_id = ANY(:ids) AND user_id = ANY(:us) ORDER BY reel_id, created_at DESC
                """, new MapSqlParameterSource().addValue("ids", uuids(reelIds)).addValue("us", uuids(byUsers)),
                rs -> { RepostRow r = new RepostRow(rs.getObject("reel_id", UUID.class), rs.getObject("user_id", UUID.class),
                        rs.getObject("author_id", UUID.class), rs.getTimestamp("created_at").toInstant()); out.put(r.reelId(), r); });
        return out;
    }

    /** Reels reposted recently by the given users (followers' feeds / Friends tab). */
    public List<RepostRow> recentRepostsBy(Collection<UUID> users, Instant since, int limit) {
        if (users == null || users.isEmpty()) return List.of();
        return jdbc.query("""
                SELECT reel_id, user_id, author_id, created_at FROM reel_reposts
                 WHERE user_id = ANY(:us) AND created_at >= :since ORDER BY created_at DESC LIMIT :l
                """, new MapSqlParameterSource().addValue("us", uuids(users)).addValue("since", ts(since)).addValue("l", limit),
                (rs, i) -> new RepostRow(rs.getObject("reel_id", UUID.class), rs.getObject("user_id", UUID.class),
                        rs.getObject("author_id", UUID.class), rs.getTimestamp("created_at").toInstant()));
    }

    // ── handles ──────────────────────────────────────────────────────────

    public Optional<Instant> lastHandleChange(UUID userId) {
        List<Instant> r = jdbc.query("SELECT changed_at FROM user_handle_history WHERE user_id = :u ORDER BY changed_at DESC LIMIT 1",
                new MapSqlParameterSource("u", userId), (rs, i) -> rs.getTimestamp(1).toInstant());
        return r.isEmpty() ? Optional.empty() : Optional.of(r.get(0));
    }

    /** True when {@code handle} is reserved for a different user (their recent old handle). */
    public boolean reservedForOther(String handle, UUID userId, Instant now) {
        Integer n = jdbc.queryForObject("""
                SELECT COUNT(*) FROM user_handle_history
                 WHERE lower(old_handle) = lower(:h) AND reserved_until > :now AND user_id <> :u
                """, new MapSqlParameterSource().addValue("h", handle).addValue("now", ts(now)).addValue("u", userId), Integer.class);
        return n != null && n > 0;
    }

    public void recordHandleChange(UUID userId, String oldHandle, String newHandle, Instant at, Instant reservedUntil) {
        jdbc.update("""
                INSERT INTO user_handle_history (user_id, old_handle, new_handle, changed_at, reserved_until)
                VALUES (:u, :o, :n, :t, :r)
                """, new MapSqlParameterSource().addValue("u", userId).addValue("o", oldHandle).addValue("n", newHandle)
                .addValue("t", ts(at)).addValue("r", ts(reservedUntil)));
    }

    /** Handles of verified accounts (the impersonation check compares against these). */
    public List<Map.Entry<UUID, String>> verifiedHandles() {
        return jdbc.query("""
                SELECT u.id, u.username FROM users u
                 WHERE u.deleted_at IS NULL AND EXISTS (SELECT 1 FROM scholar_verifications v WHERE v.user_id = u.id AND v.status = 'APPROVED')
                """, new MapSqlParameterSource(), (rs, i) -> Map.entry(rs.getObject(1, UUID.class), rs.getString(2)));
    }

    // ── people ───────────────────────────────────────────────────────────

    public record Person(UUID id, String handle, String displayName, String avatarUrl, boolean verified, boolean locked,
                         boolean active) { }

    public Map<UUID, Person> people(Collection<UUID> ids) {
        if (ids == null || ids.isEmpty()) return Map.of();
        Map<UUID, Person> out = new HashMap<>();
        Instant now = Instant.now();
        jdbc.query("""
                SELECT u.id, u.username, u.is_enabled, u.suspended_until, u.deleted_at,
                       COALESCE(NULLIF(p.display_name, ''), TRIM(COALESCE(u.fname, '') || ' ' || COALESCE(u.lname, ''))) AS display_name,
                       COALESCE(p.avatar_thumb_url, p.avatar_url) AS avatar,
                       COALESCE(p.is_profile_locked, false) AS locked,
                       EXISTS (SELECT 1 FROM scholar_verifications v WHERE v.user_id = u.id AND v.status = 'APPROVED') AS verified
                  FROM users u LEFT JOIN user_profiles p ON p.user_id = u.id
                 WHERE u.id = ANY(:ids)
                """, new MapSqlParameterSource("ids", uuids(ids)), rs -> {
            Timestamp until = rs.getTimestamp("suspended_until");
            boolean active = rs.getBoolean("is_enabled") && rs.getTimestamp("deleted_at") == null
                    && (until == null || !until.toInstant().isAfter(now));
            UUID id = rs.getObject("id", UUID.class);
            out.put(id, new Person(id, rs.getString("username"), rs.getString("display_name"), rs.getString("avatar"),
                    rs.getBoolean("verified"), rs.getBoolean("locked"), active));
        });
        return out;
    }

    /** Usernames (lower-cased) → user ids, for caption mentions. Deleted accounts are skipped. */
    public Map<String, UUID> idsByHandle(Collection<String> handles) {
        if (handles == null || handles.isEmpty()) return Map.of();
        Map<String, UUID> out = new HashMap<>();
        jdbc.query("SELECT id, lower(username) AS h FROM users WHERE lower(username) = ANY(:hs) AND deleted_at IS NULL",
                new MapSqlParameterSource("hs", handles.stream().map(String::toLowerCase).distinct().toArray(String[]::new)),
                rs -> { out.put(rs.getString("h"), rs.getObject("id", UUID.class)); });
        return out;
    }

    /** Who of {@code candidates} follows {@code user} (for FOLLOWS_YOU / MUTUAL). */
    public Set<UUID> followersAmong(UUID user, Collection<UUID> candidates) {
        if (user == null || candidates == null || candidates.isEmpty()) return Set.of();
        return Set.copyOf(jdbc.query("SELECT follower_id FROM user_follows WHERE following_id = :u AND follower_id = ANY(:c)",
                new MapSqlParameterSource().addValue("u", user).addValue("c", uuids(candidates)),
                (rs, i) -> rs.getObject(1, UUID.class)));
    }

    // ── mapping ──────────────────────────────────────────────────────────

    private static Meta map(ResultSet rs) throws SQLException {
        Array words = rs.getArray("restricted_words");
        List<String> w = words == null ? List.of() : new ArrayList<>(Arrays.asList((String[]) words.getArray()));
        return new Meta(rs.getObject("reel_id", UUID.class), rs.getObject("author_id", UUID.class),
                inst(rs, "published_at"), inst(rs, "edited_at"), rs.getObject("sound_id", UUID.class),
                rs.getString("cover_url"), rs.getBoolean("hide_like_counts"), rs.getString("comments_policy"),
                rs.getBoolean("share_allowed"), rs.getBoolean("remix_allowed"), w,
                rs.getObject("pinned_comment_id", UUID.class), inst(rs, "pinned_at"), inst(rs, "archived_at"),
                rs.getBoolean("download_allowed"), rs.getObject("remix_of_reel_id", UUID.class),
                rs.getObject("remix_of_author_id", UUID.class));
    }

    private static Instant inst(ResultSet rs, String col) throws SQLException {
        Timestamp t = rs.getTimestamp(col);
        return t == null ? null : t.toInstant();
    }

    private static Timestamp ts(Instant i) { return i == null ? null : Timestamp.from(i); }
}
