package ak.dev.nibras.app.media.video;

import ak.dev.nibras.app.common.exception.BadRequestException;
import ak.dev.nibras.app.common.exception.ForbiddenException;
import ak.dev.nibras.app.common.exception.ResourceNotFoundException;
import ak.dev.nibras.app.research.service.S3StorageService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * WebVTT caption tracks for videos (spec §9 "hooks for captions in Sorani, Kurmanji, Arabic and English from a separate
 * future service"). No speech recognition here: a track is UPLOADED — by the owner today, by a captioning service later
 * through the same call — validated, stored privately and served only to people who may watch the video.
 *
 * <ul>
 *   <li>Storage key {@code videos/{videoId}/captions/{lang}-{random}.vtt}: under the video's own prefix so deleting the
 *       video removes its captions, with an unguessable name; the media proxy refuses {@code /captions/} keys, so the only
 *       way to read one is {@code GET /api/v1/media/videos/{id}/captions/{lang}}, which applies the video's visibility.</li>
 *   <li>Validation: UTF-8, at most 256 KiB, a {@code WEBVTT} signature, and only the WebVTT cue tags
 *       ({@code c i b u v lang ruby rt} and timestamps) — no HTML, no script, no links.</li>
 * </ul>
 */
@Slf4j
@Service
public class VideoCaptionService {

    public static final Map<String, String> LANGUAGES = Map.of("ckb", "کوردی (سۆرانی)", "kmr", "Kurdî (Kurmancî)", "ar", "العربية", "en", "English");
    public static final int MAX_BYTES = 256 * 1024;
    private static final Pattern TAG = Pattern.compile("<\\s*(/?)\\s*([A-Za-z]+|\\d{2}:)[^>]*>");
    private static final Set<String> ALLOWED_TAGS = Set.of("c", "i", "b", "u", "v", "lang", "ruby", "rt");
    private static final SecureRandom RANDOM = new SecureRandom();

    /** One track as clients see it. {@code url} is the authorized read endpoint, never a storage URL. */
    public record CaptionView(String language, String label, String url, int sizeBytes) { }

    private final NamedParameterJdbcTemplate jdbc;
    private final VideoStore videos;
    private final VideoExposureGate gate;
    private final S3StorageService storage;

    public VideoCaptionService(NamedParameterJdbcTemplate jdbc, VideoStore videos, VideoExposureGate gate, S3StorageService storage) {
        this.jdbc = jdbc; this.videos = videos; this.gate = gate; this.storage = storage;
    }

    /** BF3: re-points the legacy HLS rendition when tracks change, so posts get the caption-aware master. */
    private VideoBridge bridge;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setBridge(@org.springframework.context.annotation.Lazy VideoBridge bridge) { this.bridge = bridge; }

    private void tracksChanged(UUID videoId) {
        if (bridge != null) bridge.refreshHls(videoId);
    }

    public static String lang(String raw) {
        String l = raw == null ? "" : raw.trim().toLowerCase(Locale.ROOT);
        if (l.equals("ku") || l.equals("ckb-iq") || l.equals("so")) l = "ckb";
        if (!LANGUAGES.containsKey(l)) throw new BadRequestException("Captions are supported in ckb, kmr, ar and en.", "CAPTION_LANGUAGE_UNSUPPORTED");
        return l;
    }

    /** Validates a WebVTT body and returns it normalized (LF line endings, BOM removed). Throws a 400 with a stable code. */
    public static String validate(String body) {
        if (body == null || body.isBlank()) throw new BadRequestException("The caption file is empty.", "CAPTION_EMPTY");
        if (body.getBytes(StandardCharsets.UTF_8).length > MAX_BYTES) throw new BadRequestException("Caption files can be at most 256 KB.", "CAPTION_TOO_LARGE");
        String s = body.startsWith("﻿") ? body.substring(1) : body;
        s = s.replace("\r\n", "\n").replace('\r', '\n');
        if (!(s.equals("WEBVTT") || s.startsWith("WEBVTT\n") || s.startsWith("WEBVTT ") || s.startsWith("WEBVTT\t"))) {
            throw new BadRequestException("This is not a WebVTT file (it must start with WEBVTT).", "CAPTION_NOT_WEBVTT");
        }
        if (s.indexOf('\u0000') >= 0) throw new BadRequestException("The caption file contains binary data.", "CAPTION_INVALID");
        String lower = s.toLowerCase(Locale.ROOT);
        if (lower.contains("javascript:") || lower.contains("<script") || lower.contains("<iframe") || lower.contains("<img") || lower.contains("<a ")) {
            throw new BadRequestException("Captions may contain text and WebVTT cue tags only.", "CAPTION_UNSAFE");
        }
        Matcher m = TAG.matcher(s);
        while (m.find()) {
            String name = m.group(2).toLowerCase(Locale.ROOT);
            if (name.endsWith(":")) continue;                 // <00:01.000> timestamp tag
            if (!ALLOWED_TAGS.contains(name)) throw new BadRequestException("Captions may contain text and WebVTT cue tags only.", "CAPTION_UNSAFE");
        }
        if (!s.contains("-->")) throw new BadRequestException("The caption file has no cues.", "CAPTION_NO_CUES");
        return s;
    }

    /** Adds or replaces the track of one language. Owner only. */
    public CaptionView put(UUID userId, UUID videoId, String rawLang, String body, String label) {
        VideoRow v = videos.find(videoId).orElseThrow(() -> new ResourceNotFoundException("Media", "id", videoId));
        if (!v.ownerId().equals(userId)) throw new ForbiddenException("Only the owner can change captions.", "CAPTION_NOT_OWNER");
        return store(userId, videoId, rawLang, body, label);
    }

    /** Validated write shared by the owner and staff paths; {@code actorId} is recorded as {@code created_by}. */
    private CaptionView store(UUID userId, UUID videoId, String rawLang, String body, String label) {
        String l = lang(rawLang);
        String text = validate(body);
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        String key = "videos/" + videoId + "/captions/" + l + "-" + HexFormat.of().formatHex(randomBytes(8)) + ".vtt";
        storage.putBytes(bytes, key, "text/vtt; charset=utf-8");
        String nice = label == null || label.isBlank() ? LANGUAGES.get(l) : label.strip();
        if (nice.length() > 60) nice = nice.substring(0, 60);
        List<String> old = jdbc.queryForList("SELECT storage_key FROM media_video_captions WHERE video_id = :v AND language = :l",
                Map.of("v", videoId, "l", l), String.class);
        jdbc.update("""
                INSERT INTO media_video_captions (video_id, language, label, storage_key, size_bytes, source, created_by, created_at, updated_at)
                VALUES (:v, :l, :lab, :k, :n, 'UPLOAD', :u, now(), now())
                ON CONFLICT (video_id, language) DO UPDATE SET label = :lab, storage_key = :k, size_bytes = :n, source = 'UPLOAD',
                       created_by = :u, updated_at = now()
                """, new MapSqlParameterSource("v", videoId).addValue("l", l).addValue("lab", nice).addValue("k", key)
                .addValue("n", bytes.length).addValue("u", userId));
        for (String k : old) if (!k.equals(key)) storage.delete(k);
        tracksChanged(videoId);
        log.info("[VIDEO] captions {} set on {} ({} bytes)", l, videoId, bytes.length);
        return new CaptionView(l, nice, readUrl(videoId, l), bytes.length);
    }

    public void delete(UUID userId, UUID videoId, String rawLang) {
        VideoRow v = videos.find(videoId).orElseThrow(() -> new ResourceNotFoundException("Media", "id", videoId));
        if (!v.ownerId().equals(userId)) throw new ForbiddenException("Only the owner can change captions.", "CAPTION_NOT_OWNER");
        remove(videoId, rawLang);
    }

    /** @return whether a track existed. */
    private boolean remove(UUID videoId, String rawLang) {
        String l = lang(rawLang);
        for (String k : jdbc.queryForList("SELECT storage_key FROM media_video_captions WHERE video_id = :v AND language = :l",
                Map.of("v", videoId, "l", l), String.class)) storage.delete(k);
        int n = jdbc.update("DELETE FROM media_video_captions WHERE video_id = :v AND language = :l", Map.of("v", videoId, "l", l));
        tracksChanged(videoId);
        return n > 0;
    }

    // ── BF3: staff (ADMIN / MODERATOR) caption management — any video, always with a reason, always audited ────────

    /** What staff see per track: who wrote it (the owner, a service, or a staff member) and when. */
    public record StaffCaptionView(String language, String label, int sizeBytes, String source, UUID createdBy,
                                   boolean writtenByOwner, java.time.OffsetDateTime updatedAt) { }

    public List<StaffCaptionView> staffList(UUID videoId) {
        VideoRow v = videos.find(videoId).orElseThrow(() -> new ResourceNotFoundException("Media", "id", videoId));
        return jdbc.query("""
                SELECT language, label, size_bytes, source, created_by, updated_at FROM media_video_captions
                 WHERE video_id = :v ORDER BY language
                """, Map.of("v", videoId), (rs, i) -> {
            UUID by = rs.getObject("created_by", UUID.class);
            return new StaffCaptionView(rs.getString("language"), rs.getString("label"), rs.getInt("size_bytes"),
                    rs.getString("source"), by, by != null && by.equals(v.ownerId()),
                    rs.getObject("updated_at", java.time.OffsetDateTime.class));
        });
    }

    /** The raw track for review (the controller serves it as a text/vtt attachment, never rendered as HTML). */
    public InputStream staffOpen(UUID videoId, String rawLang) {
        videos.find(videoId).orElseThrow(() -> new ResourceNotFoundException("Media", "id", videoId));
        String l = lang(rawLang);
        List<String> keys = jdbc.queryForList("SELECT storage_key FROM media_video_captions WHERE video_id = :v AND language = :l",
                Map.of("v", videoId, "l", l), String.class);
        if (keys.isEmpty()) throw new ResourceNotFoundException("Captions", "language", l);
        return storage.getObject(keys.get(0)).inputStream();
    }

    /**
     * Take a track down (abusive text, wrong language, spam) — MODERATION only. Staff can look at and remove a
     * track; they cannot write or replace one: changing a person's words is an edit, and edits are author-only.
     */
    public boolean staffDelete(UUID staffId, UUID videoId, String rawLang, String reason) {
        requireReason(reason);
        videos.find(videoId).orElseThrow(() -> new ResourceNotFoundException("Media", "id", videoId));
        String l = lang(rawLang);
        boolean existed = remove(videoId, l);
        if (existed) audit(staffId, ak.dev.nibras.app.audit.enums.AuditOperation.DELETE, videoId, "caption " + l + " removed by staff: " + reason.strip());
        return existed;
    }

    static void requireReason(String reason) {
        if (reason == null || reason.isBlank() || reason.strip().length() < 3) {
            throw new BadRequestException("Give a reason (at least 3 characters).", "REASON_REQUIRED");
        }
        if (reason.length() > 500) throw new BadRequestException("The reason is too long (max 500 characters).", "REASON_TOO_LONG");
    }

    private ak.dev.nibras.app.audit.service.AuditLogService auditLog;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setAuditLog(ak.dev.nibras.app.audit.service.AuditLogService auditLog) { this.auditLog = auditLog; }

    private void audit(UUID staffId, ak.dev.nibras.app.audit.enums.AuditOperation op, UUID videoId, String summary) {
        log.info("[VIDEO] staff {} — video {}: {}", staffId, videoId, summary);
        if (auditLog == null) return;
        String username = ak.dev.nibras.app.security.SecurityUtils.getCurrentUser().map(u -> u.getUsername()).orElse(null);
        auditLog.record(staffId, username, op, "VIDEO_CAPTION", videoId, summary);
    }

    /** Tracks the viewer may see: the owner always; anyone else only when the video itself is public. */
    public List<CaptionView> list(UUID viewerId, UUID videoId) {
        // A video the new pipeline never processed (legacy uploads) simply has no tracks: [] — the same answer for ANY
        // unknown id, so nothing about a private or missing asset is revealed. (Reading a specific track still 404s.)
        Optional<VideoRow> row = videos.find(videoId);
        if (row.isEmpty()) return List.of();
        requireVisible(viewerId, row.get());
        return tracks(videoId);
    }

    /** For the video status view (visibility already checked there). */
    public List<CaptionView> tracks(UUID videoId) {
        return jdbc.query("SELECT language, label, size_bytes FROM media_video_captions WHERE video_id = :v ORDER BY language",
                Map.of("v", videoId), (rs, i) -> new CaptionView(rs.getString(1), rs.getString(2), readUrl(videoId, rs.getString(1)), rs.getInt(3)));
    }

    /**
     * Batch form of {@link #tracks}: the caption tracks of many videos in ONE statement (perf: the reel list asked once
     * per reel). Videos without tracks are absent from the map. Visibility is the caller's job, as for {@link #tracks}.
     */
    public Map<UUID, List<CaptionView>> tracksFor(java.util.Collection<UUID> videoIds) {
        if (videoIds == null || videoIds.isEmpty()) return Map.of();
        Map<UUID, List<CaptionView>> out = new java.util.HashMap<>();
        jdbc.query("SELECT video_id, language, label, size_bytes FROM media_video_captions WHERE video_id IN (:v) ORDER BY video_id, language",
                Map.of("v", videoIds), (org.springframework.jdbc.core.RowCallbackHandler) rs -> {
                    UUID id = (UUID) rs.getObject(1);
                    out.computeIfAbsent(id, k -> new java.util.ArrayList<>())
                            .add(new CaptionView(rs.getString(2), rs.getString(3), readUrl(id, rs.getString(2)), rs.getInt(4)));
                });
        return out;
    }

    /** The track's bytes for an authorized viewer. */
    public InputStream open(UUID viewerId, UUID videoId, String rawLang) {
        VideoRow v = videos.find(videoId).orElseThrow(() -> new ResourceNotFoundException("Media", "id", videoId));
        requireVisible(viewerId, v);
        String l = lang(rawLang);
        List<String> keys = jdbc.queryForList("SELECT storage_key FROM media_video_captions WHERE video_id = :v AND language = :l",
                Map.of("v", videoId, "l", l), String.class);
        if (keys.isEmpty()) throw new ResourceNotFoundException("Captions", "language", l);
        return storage.getObject(keys.get(0)).inputStream();
    }

    private void requireVisible(UUID viewerId, VideoRow v) {
        boolean owner = viewerId != null && v.ownerId().equals(viewerId);
        if (!owner && !gate.isPublic(v.id())) throw new ResourceNotFoundException("Media", "id", v.id());
    }

    static String readUrl(UUID videoId, String lang) { return "/api/v1/media/videos/" + videoId + "/captions/" + lang; }

    private static byte[] randomBytes(int n) { byte[] b = new byte[n]; RANDOM.nextBytes(b); return b; }
}
