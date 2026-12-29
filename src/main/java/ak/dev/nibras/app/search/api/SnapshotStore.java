package ak.dev.nibras.app.search.api;

import ak.dev.nibras.app.search.SearchProperties;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.*;

/**
 * Result snapshots (spec §7.10): the first request stores the ordered ids and scores in Redis for a few minutes and returns
 * an opaque cursor that points at it, so scrolling neither reshuffles nor duplicates. If the snapshot has expired (or Redis is
 * down) the cursor still carries {@code (score, id)} of the last item, and the caller falls back to keyset pagination.
 *
 * <p>The snapshot holds ids and scores only — never content. Every page is rehydrated and re-checked by the visibility
 * gate, so a snapshot can be stale in ordering but never in what is allowed to be seen.</p>
 */
@Component
public class SnapshotStore {

    public record Entry(String type, UUID id, double score, String matched) { }

    public record Snapshot(String id, List<Entry> entries, String queryId, String correctedFrom, String normalized, String intent) { }

    public record Cursor(String snapshotId, int offset, double lastScore, UUID lastId, int page) { }

    private final StringRedisTemplate redis;
    private final ObjectMapper mapper;
    private final SearchProperties props;

    public SnapshotStore(StringRedisTemplate redis, ObjectMapper mapper, SearchProperties props) {
        this.redis = redis; this.mapper = mapper; this.props = props;
    }

    public String save(UUID viewer, List<Entry> entries, String queryId, String correctedFrom, String normalized, String intent) {
        String id = UUID.randomUUID().toString().replace("-", "").substring(0, 16);
        try {
            redis.opsForValue().set("search:snap:" + id, mapper.writeValueAsString(new Snapshot(id, entries, queryId, correctedFrom, normalized, intent)),
                    Duration.ofSeconds(props.getLimits().getSnapshotTtlSeconds()));
        } catch (Exception e) { /* keyset fallback covers it */ }
        return id;
    }

    public Optional<Snapshot> load(String id) {
        try {
            String json = redis.opsForValue().get("search:snap:" + id);
            return json == null ? Optional.empty() : Optional.of(mapper.readValue(json, new TypeReference<Snapshot>() { }));
        } catch (Exception e) { return Optional.empty(); }
    }

    public static String encode(Cursor c) {
        String raw = c.snapshotId() + "|" + c.offset() + "|" + c.lastScore() + "|" + (c.lastId() == null ? "" : c.lastId()) + "|" + c.page();
        return Base64.getUrlEncoder().withoutPadding().encodeToString(raw.getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    /** Null for anything that is not a cursor this class wrote — a tampered or foreign cursor is simply a first page. */
    public static Cursor decode(String token) {
        if (token == null || token.isBlank()) return null;
        try {
            String[] p = new String(Base64.getUrlDecoder().decode(token), java.nio.charset.StandardCharsets.UTF_8).split("\\|", -1);
            if (p.length != 5) return null;
            return new Cursor(p[0], Integer.parseInt(p[1]), Double.parseDouble(p[2]), p[3].isEmpty() ? null : UUID.fromString(p[3]), Integer.parseInt(p[4]));
        } catch (Exception e) { return null; }
    }
}
