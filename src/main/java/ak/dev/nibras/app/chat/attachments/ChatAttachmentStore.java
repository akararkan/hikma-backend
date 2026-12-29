package ak.dev.nibras.app.chat.attachments;

import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * PostgreSQL access for {@code chat_attachments}. Every state change is a compare-and-set on the current state, so
 * a retry, a replayed message or the sweeper can never move an attachment through an illegal transition
 * ({@link AttachmentState#next()}).
 */
@Component
public class ChatAttachmentStore {

    private final NamedParameterJdbcTemplate jdbc;

    public ChatAttachmentStore(NamedParameterJdbcTemplate jdbc) { this.jdbc = jdbc; }

    private static final RowMapper<ChatAttachment> MAP = (rs, i) -> map(rs);

    private static ChatAttachment map(ResultSet rs) throws SQLException {
        return new ChatAttachment(
                rs.getObject("id", UUID.class), rs.getObject("uploader_id", UUID.class), rs.getObject("conversation_id", UUID.class),
                (Long) rs.getObject("message_id"),
                AttachmentKind.valueOf(rs.getString("kind")), AttachmentState.valueOf(rs.getString("state")),
                rs.getString("display_name"), rs.getString("mime_type"), (Long) rs.getObject("size_bytes"), rs.getLong("declared_size_bytes"),
                rs.getString("sha256"), rs.getString("storage_key"), rs.getString("thumbnail_key"),
                rs.getObject("asset_id", UUID.class), rs.getObject("upload_session_id", UUID.class),
                (Integer) rs.getObject("duration_ms"), rs.getBytes("waveform"), rs.getBoolean("no_sound"),
                (Integer) rs.getObject("width"), (Integer) rs.getObject("height"), rs.getString("blurhash"),
                rs.getString("scan_result"), rs.getString("fail_code"), rs.getInt("attempts"), rs.getBoolean("download_only"),
                rs.getObject("created_at", OffsetDateTime.class), rs.getObject("updated_at", OffsetDateTime.class),
                rs.getObject("ready_at", OffsetDateTime.class), rs.getObject("deleted_at", OffsetDateTime.class),
                hasColumn(rs, "view_once") && rs.getBoolean("view_once"),
                hasColumn(rs, "view_once_expires_at") ? rs.getObject("view_once_expires_at", OffsetDateTime.class) : null);
    }

    /** Tolerates a database that has not applied 020 yet (the row mapper must never break the legacy read path). */
    private static boolean hasColumn(ResultSet rs, String column) {
        try { rs.findColumn(column); return true; } catch (SQLException e) { return false; }
    }

    // ── create / read ────────────────────────────────────────────────────────

    public void insertDeclared(UUID id, UUID uploaderId, UUID conversationId, AttachmentKind kind, String displayName,
                               String declaredMime, long declaredSize, UUID uploadSessionId, boolean downloadOnly) {
        jdbc.update("""
                INSERT INTO chat_attachments (id, uploader_id, conversation_id, kind, state, display_name, declared_mime,
                    declared_size_bytes, upload_session_id, download_only)
                VALUES (:id, :uploader, :conv, :kind, 'UPLOADING', :name, :mime, :size, :session, :dl)
                """, new MapSqlParameterSource("id", id).addValue("uploader", uploaderId).addValue("conv", conversationId)
                .addValue("kind", kind.name()).addValue("name", displayName).addValue("mime", declaredMime)
                .addValue("size", declaredSize).addValue("session", uploadSessionId).addValue("dl", downloadOnly));
    }

    public Optional<ChatAttachment> find(UUID id) {
        List<ChatAttachment> l = jdbc.query("SELECT * FROM chat_attachments WHERE id = :id", new MapSqlParameterSource("id", id), MAP);
        return l.isEmpty() ? Optional.empty() : Optional.of(l.get(0));
    }

    public List<ChatAttachment> findAll(Collection<UUID> ids) {
        if (ids == null || ids.isEmpty()) return List.of();
        return jdbc.query("SELECT * FROM chat_attachments WHERE id IN (:ids)", new MapSqlParameterSource("ids", ids), MAP);
    }

    public List<ChatAttachment> findByMessage(long messageId) {
        return jdbc.query("SELECT * FROM chat_attachments WHERE message_id = :m ORDER BY created_at", new MapSqlParameterSource("m", messageId), MAP);
    }

    /** The READY, not-deleted attachment of this conversation stored under {@code key} (message refs carry keys). */
    public Optional<ChatAttachment> findByKey(UUID conversationId, String key) {
        List<ChatAttachment> l = jdbc.query("""
                SELECT * FROM chat_attachments WHERE conversation_id = :c AND storage_key = :k ORDER BY created_at DESC LIMIT 1
                """, new MapSqlParameterSource("c", conversationId).addValue("k", key), MAP);
        return l.isEmpty() ? Optional.empty() : Optional.of(l.get(0));
    }

    public List<ChatAttachment> findByKeys(Collection<String> keys) {
        if (keys == null || keys.isEmpty()) return List.of();
        return jdbc.query("SELECT * FROM chat_attachments WHERE storage_key IN (:k) AND state <> 'DELETED'", new MapSqlParameterSource("k", keys), MAP);
    }

    // ── transitions (compare-and-set) ────────────────────────────────────────

    /** UPLOADING|FAILED → PROCESSING, recording what the ingest produced. */
    public boolean markProcessing(UUID id, String storageKey, UUID assetId, long sizeBytes, String mime, String thumbnailKey,
                                  Integer width, Integer height, Integer durationMs) {
        return jdbc.update("""
                UPDATE chat_attachments SET state = 'PROCESSING', storage_key = :key, asset_id = :asset, size_bytes = :size,
                       mime_type = :mime, thumbnail_key = :thumb, width = :w, height = :h, duration_ms = COALESCE(:dur, duration_ms),
                       fail_code = NULL, updated_at = now()
                WHERE id = :id AND state IN ('UPLOADING', 'FAILED')
                """, new MapSqlParameterSource("id", id).addValue("key", storageKey).addValue("asset", assetId)
                .addValue("size", sizeBytes).addValue("mime", mime).addValue("thumb", thumbnailKey)
                .addValue("w", width).addValue("h", height).addValue("dur", durationMs)) > 0;
    }

    /** PROCESSING → READY. The processor may have changed the key/mime/size (voice normalisation). */
    public boolean markReady(UUID id, String storageKey, String mime, long sizeBytes, String sha256, Integer durationMs,
                             byte[] waveform, boolean noSound, String scanResult) {
        return jdbc.update("""
                UPDATE chat_attachments SET state = 'READY', storage_key = :key, mime_type = :mime, size_bytes = :size,
                       sha256 = COALESCE(:sha, sha256), duration_ms = COALESCE(:dur, duration_ms),
                       waveform = COALESCE(:wf, waveform), no_sound = :ns, scan_result = :scan, ready_at = now(), updated_at = now(), fail_code = NULL
                WHERE id = :id AND state = 'PROCESSING'
                """, new MapSqlParameterSource("id", id).addValue("key", storageKey).addValue("mime", mime).addValue("size", sizeBytes)
                .addValue("sha", sha256).addValue("dur", durationMs).addValue("wf", waveform).addValue("ns", noSound)
                .addValue("scan", scanResult)) > 0;
    }

    /** UPLOADING|PROCESSING → FAILED (retryable by the sender). */
    public boolean markFailed(UUID id, String code) {
        return jdbc.update("""
                UPDATE chat_attachments SET state = 'FAILED', fail_code = :code, updated_at = now()
                WHERE id = :id AND state IN ('UPLOADING', 'PROCESSING')
                """, new MapSqlParameterSource("id", id).addValue("code", code)) > 0;
    }

    /** → BLOCKED (virus, forbidden type, policy). Allowed from UPLOADING, PROCESSING and READY (a later re-scan). */
    public boolean markBlocked(UUID id, String code, String scanResult) {
        return jdbc.update("""
                UPDATE chat_attachments SET state = 'BLOCKED', fail_code = :code, scan_result = COALESCE(:scan, scan_result), updated_at = now()
                WHERE id = :id AND state IN ('UPLOADING', 'PROCESSING', 'READY')
                """, new MapSqlParameterSource("id", id).addValue("code", code).addValue("scan", scanResult)) > 0;
    }

    public int bumpAttempts(UUID id) {
        return jdbc.queryForObject("UPDATE chat_attachments SET attempts = attempts + 1, updated_at = now() WHERE id = :id RETURNING attempts",
                new MapSqlParameterSource("id", id), Integer.class);
    }

    /** Any state → DELETED, scheduling the object's removal after the safety delay (§2.4). */
    public boolean markDeleted(UUID id, Instant purgeAfter) {
        return jdbc.update("""
                UPDATE chat_attachments SET state = 'DELETED', deleted_at = now(), purge_after = :purge, updated_at = now()
                WHERE id = :id AND state <> 'DELETED'
                """, new MapSqlParameterSource("id", id).addValue("purge", OffsetDateTime.ofInstant(purgeAfter, java.time.ZoneOffset.UTC))) > 0;
    }

    public int markDeletedByMessage(long messageId, Instant purgeAfter) {
        return jdbc.update("""
                UPDATE chat_attachments SET state = 'DELETED', deleted_at = now(), purge_after = :purge, updated_at = now()
                WHERE message_id = :m AND state <> 'DELETED'
                """, new MapSqlParameterSource("m", messageId).addValue("purge", OffsetDateTime.ofInstant(purgeAfter, java.time.ZoneOffset.UTC)));
    }

    public List<ChatAttachment> deleteAllByUploader(UUID uploaderId, Instant purgeAfter) {
        List<ChatAttachment> rows = jdbc.query("SELECT * FROM chat_attachments WHERE uploader_id = :u AND state <> 'DELETED'",
                new MapSqlParameterSource("u", uploaderId), MAP);
        jdbc.update("""
                UPDATE chat_attachments SET state = 'DELETED', deleted_at = now(), purge_after = :purge, updated_at = now()
                WHERE uploader_id = :u AND state <> 'DELETED'
                """, new MapSqlParameterSource("u", uploaderId).addValue("purge", OffsetDateTime.ofInstant(purgeAfter, java.time.ZoneOffset.UTC)));
        return rows;
    }

    /**
     * Links READY attachments of {@code uploaderId} in {@code conversationId} that are not yet attached to a
     * message. Returns how many were linked — the caller compares it with the number it asked for.
     */
    public int linkToMessage(Collection<UUID> ids, long messageId, UUID uploaderId, UUID conversationId, Instant expiresAt) {
        if (ids == null || ids.isEmpty()) return 0;
        return jdbc.update("""
                UPDATE chat_attachments SET message_id = :m, expires_at = :exp, updated_at = now()
                WHERE id IN (:ids) AND uploader_id = :u AND conversation_id = :c AND state = 'READY' AND message_id IS NULL
                """, new MapSqlParameterSource("ids", ids).addValue("m", messageId).addValue("u", uploaderId).addValue("c", conversationId)
                .addValue("exp", expiresAt == null ? null : OffsetDateTime.ofInstant(expiresAt, java.time.ZoneOffset.UTC)));
    }

    /** A send that failed after linking: free the attachments again so the sender can retry. */
    public int unlinkMessage(long messageId) {
        return jdbc.update("UPDATE chat_attachments SET message_id = NULL, expires_at = NULL, updated_at = now() WHERE message_id = :m AND state = 'READY'",
                new MapSqlParameterSource("m", messageId));
    }

    /**
     * Forward by reference (§4.5): a READY row of the TARGET conversation pointing at the same stored object, so the
     * forwarded copy survives the original being deleted. The object is purged only when no live row references it.
     */
    public void insertReference(ChatAttachment src, UUID newId, UUID forwarderId, UUID targetConversationId, long newMessageId, Instant expiresAt) {
        jdbc.update("""
                INSERT INTO chat_attachments (id, uploader_id, conversation_id, message_id, kind, state, display_name, mime_type, declared_mime,
                    size_bytes, declared_size_bytes, sha256, storage_key, thumbnail_key, asset_id, duration_ms, waveform, no_sound,
                    width, height, blurhash, scan_result, download_only, ready_at, expires_at)
                VALUES (:id, :u, :c, :m, :kind, 'READY', :name, :mime, :mime, :size, :size, :sha, :key, :thumb, :asset, :dur, :wf, :ns,
                    :w, :h, :bh, :scan, :dl, now(), :exp)
                """, new MapSqlParameterSource("id", newId).addValue("u", forwarderId).addValue("c", targetConversationId)
                .addValue("m", newMessageId).addValue("kind", src.kind().name()).addValue("name", src.displayName())
                .addValue("mime", src.mimeType()).addValue("size", src.sizeBytes() == null ? src.declaredSizeBytes() : src.sizeBytes())
                .addValue("sha", src.sha256()).addValue("key", src.storageKey()).addValue("thumb", src.thumbnailKey())
                .addValue("asset", src.assetId()).addValue("dur", src.durationMs()).addValue("wf", src.waveform())
                .addValue("ns", src.noSound()).addValue("w", src.width()).addValue("h", src.height()).addValue("bh", src.blurhash())
                .addValue("scan", src.scanResult()).addValue("dl", src.downloadOnly())
                .addValue("exp", expiresAt == null ? null : OffsetDateTime.ofInstant(expiresAt, java.time.ZoneOffset.UTC)));
    }

    /** Other rows that still reference the same object — the object must not be purged while any exists. */
    public int countOtherLiveReferences(String storageKey, UUID exceptId) {
        Integer n = jdbc.queryForObject("SELECT count(*) FROM chat_attachments WHERE storage_key = :k AND id <> :id AND state <> 'DELETED'",
                new MapSqlParameterSource("k", storageKey).addValue("id", exceptId), Integer.class);
        return n == null ? 0 : n;
    }

    /** READY attachments whose disappearing-message time has come (the message itself expires via its own TTL). */
    public List<ChatAttachment> findExpired(Instant now, int limit) {
        return jdbc.query("SELECT * FROM chat_attachments WHERE state = 'READY' AND expires_at IS NOT NULL AND expires_at <= :t ORDER BY expires_at LIMIT :n",
                new MapSqlParameterSource("t", OffsetDateTime.ofInstant(now, java.time.ZoneOffset.UTC)).addValue("n", limit), MAP);
    }

    // ── queries for limits, sweeping and purge ───────────────────────────────

    /** Bytes the user has declared since {@code since} (failed and blocked rows do not count against the quota). */
    public long bytesSince(UUID uploaderId, Instant since) {
        Long v = jdbc.queryForObject("""
                SELECT COALESCE(SUM(COALESCE(size_bytes, declared_size_bytes)), 0) FROM chat_attachments
                WHERE uploader_id = :u AND created_at >= :since AND state NOT IN ('FAILED', 'BLOCKED', 'DELETED')
                """, new MapSqlParameterSource("u", uploaderId).addValue("since", OffsetDateTime.ofInstant(since, java.time.ZoneOffset.UTC)), Long.class);
        return v == null ? 0 : v;
    }

    public List<ChatAttachment> findStuckProcessing(Instant olderThan, int limit) {
        return jdbc.query("SELECT * FROM chat_attachments WHERE state = 'PROCESSING' AND updated_at < :t ORDER BY updated_at LIMIT :n",
                new MapSqlParameterSource("t", OffsetDateTime.ofInstant(olderThan, java.time.ZoneOffset.UTC)).addValue("n", limit), MAP);
    }

    public List<ChatAttachment> findAbandonedUploads(Instant olderThan, int limit) {
        return jdbc.query("SELECT * FROM chat_attachments WHERE state = 'UPLOADING' AND created_at < :t ORDER BY created_at LIMIT :n",
                new MapSqlParameterSource("t", OffsetDateTime.ofInstant(olderThan, java.time.ZoneOffset.UTC)).addValue("n", limit), MAP);
    }

    public List<ChatAttachment> findDuePurge(Instant now, int limit) {
        return jdbc.query("SELECT * FROM chat_attachments WHERE purge_after IS NOT NULL AND purge_after <= :t AND storage_key IS NOT NULL ORDER BY purge_after LIMIT :n",
                new MapSqlParameterSource("t", OffsetDateTime.ofInstant(now, java.time.ZoneOffset.UTC)).addValue("n", limit), MAP);
    }

    /** After the object is gone: forget its key so the row can never point at a stranger's object. */
    public void clearStorage(UUID id) {
        jdbc.update("UPDATE chat_attachments SET storage_key = NULL, thumbnail_key = NULL, purge_after = NULL, updated_at = now() WHERE id = :id",
                new MapSqlParameterSource("id", id));
    }

    // ── BF1: worker-lane claim ───────────────────────────────────────────────

    /**
     * Claims a PROCESSING row for {@code workerId}: succeeds when nobody holds it or the holder's lease
     * ({@code leaseSeconds}) has run out. Exactly one worker processes a row at a time, whatever the broker redelivers.
     */
    public boolean claim(UUID id, String workerId, int leaseSeconds) {
        return jdbc.update("""
                UPDATE chat_attachments SET claimed_by = :w, claimed_at = now()
                WHERE id = :id AND state = 'PROCESSING'
                  AND (claimed_by IS NULL OR claimed_by = :w OR claimed_at < now() - make_interval(secs => :lease))
                """, new MapSqlParameterSource("id", id).addValue("w", workerId).addValue("lease", leaseSeconds)) > 0;
    }

    public void releaseClaim(UUID id, String workerId) {
        jdbc.update("UPDATE chat_attachments SET claimed_by = NULL, claimed_at = NULL WHERE id = :id AND claimed_by = :w",
                new MapSqlParameterSource("id", id).addValue("w", workerId));
    }

    // ── BF1: view-once ────────────────────────────────────────────────────────

    /** Marks READY, not-yet-sent attachments as view-once (before the send links them). Returns how many. */
    public int markViewOnce(Collection<UUID> ids, UUID uploaderId, Instant expiresAt) {
        if (ids == null || ids.isEmpty()) return 0;
        return jdbc.update("""
                UPDATE chat_attachments SET view_once = true, view_once_expires_at = :exp, updated_at = now()
                WHERE id IN (:ids) AND uploader_id = :u AND state = 'READY' AND message_id IS NULL
                """, new MapSqlParameterSource("ids", ids).addValue("u", uploaderId)
                .addValue("exp", OffsetDateTime.ofInstant(expiresAt, java.time.ZoneOffset.UTC)));
    }

    /** Moves the stored object key (the object was copied to a private prefix). */
    public boolean moveKey(UUID id, String fromKey, String toKey) {
        return jdbc.update("UPDATE chat_attachments SET storage_key = :to, updated_at = now() WHERE id = :id AND storage_key = :from",
                new MapSqlParameterSource("id", id).addValue("from", fromKey).addValue("to", toKey)) > 0;
    }

    /** Records the open. False when this user had already opened it (the primary key is the rule). */
    public boolean recordViewOnceOpen(UUID attachmentId, UUID userId) {
        return jdbc.update("""
                INSERT INTO chat_view_once_opens (attachment_id, user_id) VALUES (:a, :u) ON CONFLICT DO NOTHING
                """, new MapSqlParameterSource("a", attachmentId).addValue("u", userId)) > 0;
    }

    /** Which of {@code attachmentIds} {@code userId} has opened. */
    public java.util.Set<UUID> openedBy(UUID userId, Collection<UUID> attachmentIds) {
        if (attachmentIds == null || attachmentIds.isEmpty()) return java.util.Set.of();
        return new java.util.HashSet<>(jdbc.queryForList(
                "SELECT attachment_id FROM chat_view_once_opens WHERE user_id = :u AND attachment_id IN (:a)",
                new MapSqlParameterSource("u", userId).addValue("a", attachmentIds), UUID.class));
    }

    /** How many distinct recipients opened each attachment. */
    public Map<UUID, Integer> openCounts(Collection<UUID> attachmentIds) {
        if (attachmentIds == null || attachmentIds.isEmpty()) return Map.of();
        Map<UUID, Integer> out = new java.util.HashMap<>();
        jdbc.query("SELECT attachment_id, count(*) AS n FROM chat_view_once_opens WHERE attachment_id IN (:a) GROUP BY attachment_id",
                new MapSqlParameterSource("a", attachmentIds),
                rs -> { out.put(rs.getObject("attachment_id", UUID.class), rs.getInt("n")); });
        return out;
    }

    /** READY view-once attachments whose open window has closed. */
    public List<ChatAttachment> findViewOnceExpired(Instant now, int limit) {
        return jdbc.query("""
                SELECT * FROM chat_attachments WHERE view_once AND state = 'READY' AND view_once_expires_at <= :t
                ORDER BY view_once_expires_at LIMIT :n
                """, new MapSqlParameterSource("t", OffsetDateTime.ofInstant(now, java.time.ZoneOffset.UTC)).addValue("n", limit), MAP);
    }

    // ── BF1: admin take-down ────────────────────────────────────────────────

    /** Any non-deleted state → DELETED now, recording who and why; the object is purged on the next sweep. */
    public boolean takeDown(UUID id, UUID adminId, String reason) {
        return jdbc.update("""
                UPDATE chat_attachments SET state = 'DELETED', deleted_at = now(), purge_after = now(), updated_at = now(),
                       taken_down_by = :admin, taken_down_reason = :reason
                WHERE id = :id AND state <> 'DELETED'
                """, new MapSqlParameterSource("id", id).addValue("admin", adminId).addValue("reason", reason)) > 0;
    }

    public List<ChatAttachment> findLiveByUploader(UUID uploaderId) {
        return jdbc.query("SELECT * FROM chat_attachments WHERE uploader_id = :u AND state <> 'DELETED' ORDER BY created_at DESC",
                new MapSqlParameterSource("u", uploaderId), MAP);
    }
}
