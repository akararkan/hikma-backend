package ak.dev.nibras.app.post.actions;

import lombok.RequiredArgsConstructor;
import org.springframework.data.cassandra.core.cql.CqlOperations;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * The one place that writes {@code posts_by_id} with a lightweight transaction (docs/post-actions/DESIGN.md):
 * {@code UPDATE ... IF version = ? AND status = ?}. An edit, a delete and a restore all go through it, so a delete that races
 * an edit (or two edits on two devices) has exactly one winner; the loser gets {@code false} and re-reads. It replaces the
 * whole-row {@code save()} of a row read earlier, which could resurrect a deleted post or overwrite a moderation hold.
 *
 * <p>A NULL {@code version} means 0 (every older row), and is matched with {@code IF version = null}. A column set to
 * {@code null} is cleared. Only plain values are bound (strings, numbers, booleans, instants, UUIDs, lists of strings).</p>
 */
@Component
@RequiredArgsConstructor
public class PostLwt {

    private final CqlOperations cql;

    /** The statement text and its bound values, separated from the call so it can be tested without a database. */
    public record Statement(String cql, List<Object> args) { }

    public static Statement build(UUID postId, Long expectedVersion, String expectedStatus, Map<String, Object> set) {
        if (set == null || set.isEmpty()) throw new IllegalArgumentException("nothing to set");
        StringBuilder sb = new StringBuilder("UPDATE posts_by_id SET ");
        List<Object> args = new ArrayList<>();
        boolean first = true;
        for (Map.Entry<String, Object> e : set.entrySet()) {
            if (!e.getKey().matches("[a-z_]+")) throw new IllegalArgumentException("bad column");
            if (!first) sb.append(", ");
            first = false;
            sb.append(e.getKey()).append(" = ?");
            args.add(e.getValue());
        }
        sb.append(" WHERE id = ? IF ");
        args.add(postId);
        if (expectedVersion == null || expectedVersion == 0L) {
            sb.append("version = null");
        } else {
            sb.append("version = ?");
            args.add(expectedVersion);
        }
        if (expectedStatus == null) {
            sb.append(" AND status = null");
        } else {
            sb.append(" AND status = ?");
            args.add(expectedStatus);
        }
        return new Statement(sb.toString(), args);
    }

    /** The columns a purge empties: the author's words and files go; ids, type, author and dates stay so reports and holds still resolve. */
    public static Map<String, Object> scrubSet(java.time.Instant now) {
        Map<String, Object> m = new java.util.LinkedHashMap<>();
        for (String c : new String[]{"text_content", "media_urls", "media_types", "media_ids", "thumbnail_url", "layout_json", "share_link",
                "audio_track_url", "audio_track_name", "location_name", "location_lat", "location_lng", "status_before_delete",
                "purge_after", "moderator_hold", "limited"}) {
            m.put(c, null);
        }
        m.put("updated_at", now);
        return m;
    }

    /**
     * Empties a purged row, but ONLY while it is still DELETED ({@code IF status = 'DELETED'}): a purge that lost its claim to a
     * restore or a moderator takedown must never scrub a live post (review H2). {@code true} when the row was emptied.
     */
    public boolean scrub(UUID postId, java.time.Instant now) {
        Map<String, Object> set = scrubSet(now);
        StringBuilder sb = new StringBuilder("UPDATE posts_by_id SET ");
        List<Object> args = new ArrayList<>();
        for (Map.Entry<String, Object> e : set.entrySet()) {
            if (!args.isEmpty()) sb.append(", ");
            sb.append(e.getKey()).append(" = ?");
            args.add(e.getValue());
        }
        sb.append(" WHERE id = ? IF status = 'DELETED'");
        args.add(postId);
        return cql.execute(sb.toString(), args.toArray());
    }

    /** Applies a {@code set} map to an in-memory row, so the caller returns what it just wrote without re-reading. */
    @SuppressWarnings("unchecked")
    public static void applyTo(ak.dev.nibras.app.post.cassandra.entity.PostByIdEntity p, Map<String, Object> set) {
        for (Map.Entry<String, Object> e : set.entrySet()) {
            Object v = e.getValue();
            switch (e.getKey()) {
                case "text_content" -> p.setTextContent((String) v);
                case "visibility" -> p.setVisibility((String) v);
                case "status" -> p.setStatus((String) v);
                case "location_name" -> p.setLocationName((String) v);
                case "location_lat" -> p.setLocationLat((Double) v);
                case "location_lng" -> p.setLocationLng((Double) v);
                case "topic_id" -> p.setTopicId((Integer) v);
                case "limited" -> p.setLimited((Boolean) v);
                case "media_urls" -> p.setMediaUrls((List<String>) v);
                case "media_types" -> p.setMediaTypes((List<String>) v);
                case "media_ids" -> p.setMediaIds((List<String>) v);
                case "thumbnail_url" -> p.setThumbnailUrl((String) v);
                case "layout_json" -> p.setLayoutJson((String) v);
                case "share_link" -> p.setShareLink((String) v);
                case "audio_track_url" -> p.setAudioTrackUrl((String) v);
                case "audio_track_name" -> p.setAudioTrackName((String) v);
                case "version" -> p.setVersion((Long) v);
                case "edited_at" -> p.setEditedAt((java.time.Instant) v);
                case "deleted_at" -> p.setDeletedAt((java.time.Instant) v);
                case "purge_after" -> p.setPurgeAfter((java.time.Instant) v);
                case "status_before_delete" -> p.setStatusBeforeDelete((String) v);
                case "moderator_hold" -> p.setModeratorHold((Boolean) v);
                case "updated_at" -> p.setUpdatedAt((java.time.Instant) v);
                default -> throw new IllegalArgumentException("unknown posts_by_id column " + e.getKey());
            }
        }
    }

    /** {@code true} when the row was at the expected version and status and the columns were written. */
    public boolean update(UUID postId, Long expectedVersion, String expectedStatus, Map<String, Object> set) {
        Statement s = build(postId, expectedVersion, expectedStatus, set);
        return cql.execute(s.cql(), s.args().toArray());
    }
}
