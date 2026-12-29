package ak.dev.nibras.app.search.index;

import ak.dev.nibras.app.post.cassandra.entity.PostByIdEntity;
import ak.dev.nibras.app.post.cassandra.repository.PostByIdRepository;
import ak.dev.nibras.app.search.SearchProperties;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.cassandra.core.query.CassandraPageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Slice;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;

import java.nio.ByteBuffer;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Full reindex (spec §5.3): resumable, throttled, and safe to run while the system serves traffic. It walks the authoritative
 * store page by page, writes the Cassandra paging state into {@code search_reindex_state} after every page, and can be paused;
 * a later start continues from the stored cursor. Documents are written with the version bump, and de-indexable posts are
 * removed — so the run both fills gaps and repairs drift.
 *
 * <p>For an ANALYZER change use a new index generation instead: the PG engine has one table, so a change to normalization is
 * "reindex with bump" — the runbook in docs/search/TAG_SEARCH.md lists the steps.</p>
 */
@Slf4j
@Service
public class SearchReindexService {

    public static final String JOB = "reindex";

    private final PostByIdRepository posts;
    private final SearchIndexer indexer;
    private final SearchProperties props;
    private final NamedParameterJdbcTemplate jdbc;
    private final AtomicBoolean running = new AtomicBoolean();
    private final AtomicBoolean pauseRequested = new AtomicBoolean();

    public SearchReindexService(PostByIdRepository posts, SearchIndexer indexer, SearchProperties props, NamedParameterJdbcTemplate jdbc) {
        this.posts = posts; this.indexer = indexer; this.props = props; this.jdbc = jdbc;
    }

    public Map<String, Object> status() {
        Map<String, Object> m = new LinkedHashMap<>();
        jdbc.query("SELECT cursor, processed, state, started_at, updated_at FROM search_reindex_state WHERE id = :id", Map.of("id", JOB), rs -> {
            m.put("state", rs.getString("state")); m.put("processed", rs.getLong("processed")); m.put("hasCursor", rs.getString("cursor") != null);
            m.put("startedAt", rs.getTimestamp("started_at")); m.put("updatedAt", rs.getTimestamp("updated_at"));
        });
        if (m.isEmpty()) m.put("state", "NEVER_RUN");
        m.put("running", running.get());
        return m;
    }

    /** Starts (fresh=true) or resumes (fresh=false) in the background. Returns false when a run is already in progress. */
    public boolean start(boolean fresh) {
        if (!running.compareAndSet(false, true)) return false;
        pauseRequested.set(false);
        if (fresh) jdbc.update("INSERT INTO search_reindex_state (id, state, processed, cursor, started_at, updated_at) VALUES (:id, 'RUNNING', 0, NULL, now(), now()) "
                + "ON CONFLICT (id) DO UPDATE SET state = 'RUNNING', processed = 0, cursor = NULL, started_at = now(), updated_at = now()", Map.of("id", JOB));
        else jdbc.update("INSERT INTO search_reindex_state (id, state, updated_at) VALUES (:id, 'RUNNING', now()) ON CONFLICT (id) DO UPDATE SET state = 'RUNNING', updated_at = now()", Map.of("id", JOB));
        runAsync();
        return true;
    }

    public void pause() { pauseRequested.set(true); }

    @Async
    public void runAsync() {
        try { run(); }
        catch (Exception e) {
            log.error("[SEARCH] reindex failed: {}", e.getMessage());
            jdbc.update("UPDATE search_reindex_state SET state = 'FAILED', updated_at = now() WHERE id = :id", Map.of("id", JOB));
        } finally { running.set(false); }
    }

    /** Synchronous core (also used by tests). */
    public long run() {
        String cursor = jdbc.query("SELECT cursor FROM search_reindex_state WHERE id = :id", Map.of("id", JOB), rs -> rs.next() ? rs.getString(1) : null);
        long processed = jdbc.query("SELECT processed FROM search_reindex_state WHERE id = :id", Map.of("id", JOB), rs -> rs.next() ? rs.getLong(1) : 0L);
        Pageable pageable = cursor == null ? CassandraPageRequest.first(200) : CassandraPageRequest.of(org.springframework.data.domain.PageRequest.of(0, 200), ByteBuffer.wrap(Base64.getDecoder().decode(cursor)));
        long perSecond = Math.max(1, props.getIndex().getReindexPerSecond());
        while (true) {
            long t0 = System.nanoTime();
            Slice<PostByIdEntity> slice = posts.findAll(pageable);
            int n = 0;
            for (PostByIdEntity p : slice.getContent()) {
                try { indexer.indexPost(p.getId(), true); n++; } catch (Exception e) { log.warn("[SEARCH] reindex of {} failed: {}", p.getId(), e.getMessage()); }
            }
            processed += n;
            String next = null;
            if (slice.hasNext() && slice.nextPageable() instanceof CassandraPageRequest cpr && cpr.getPagingState() != null) {
                ByteBuffer bb = cpr.getPagingState().duplicate();
                byte[] b = new byte[bb.remaining()];
                bb.get(b);
                next = Base64.getEncoder().encodeToString(b);
            }
            boolean done = !slice.hasNext();
            jdbc.update("UPDATE search_reindex_state SET cursor = :c, processed = :p, state = :s, updated_at = now() WHERE id = :id",
                    new MapSqlParameterSource("c", next).addValue("p", processed).addValue("s", done ? "DONE" : "RUNNING").addValue("id", JOB));
            if (done) break;
            if (pauseRequested.get()) { jdbc.update("UPDATE search_reindex_state SET state = 'PAUSED' WHERE id = :id", Map.of("id", JOB)); break; }
            // throttle: n documents should take at least n / perSecond seconds
            long minNanos = (long) (n * 1_000_000_000.0 / perSecond), spent = System.nanoTime() - t0;
            if (spent < minNanos) { try { Thread.sleep((minNanos - spent) / 1_000_000); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); break; } }
            pageable = slice.nextPageable();
        }
        return processed;
    }

    // ── nightly reconciliation (spec §5.3) ──────────────────────────────────────

    public record Drift(int checked, int shouldNotExist, int stale, int missing, int repaired, boolean overThreshold) { }

    /**
     * Compares the index with the authoritative store and repairs drift: documents that must not exist (post gone, held, rejected,
     * private…), stale documents (the post changed after the document's version), and — within a bounded Cassandra window per run —
     * published posts that have no document. Alert when drift exceeds a small threshold.
     */
    public Drift reconcile(int maxRepairs) {
        int checked = 0, gone = 0, stale = 0, missing = 0, repaired = 0;
        UUID after = new UUID(0, 0);
        int batch = props.getIndex().getReconcileBatch();
        while (repaired < maxRepairs) {
            List<Map<String, Object>> docs = jdbc.queryForList("SELECT content_type, content_id, version FROM search_documents WHERE content_id > :a ORDER BY content_id LIMIT :n",
                    new MapSqlParameterSource("a", after).addValue("n", batch));
            if (docs.isEmpty()) break;
            List<UUID> ids = docs.stream().map(d -> (UUID) d.get("content_id")).toList();
            Map<UUID, PostByIdEntity> live = new HashMap<>();
            for (PostByIdEntity p : posts.findAllById(ids)) live.put(p.getId(), p);
            for (Map<String, Object> d : docs) {
                UUID id = (UUID) d.get("content_id");
                after = id;
                checked++;
                PostByIdEntity p = live.get(id);
                boolean remove = p == null || indexer.notIndexableReason(p) != null;
                if (remove) { gone++; try { indexer.indexPost(id, false); repaired++; } catch (Exception e) { log.warn("[SEARCH] repair of {} failed: {}", id, e.getMessage()); } continue; }
                long version = ((Number) d.get("version")).longValue();
                long current = Math.max(p.getUpdatedAt() == null ? 0 : p.getUpdatedAt().toEpochMilli(), p.getCreatedAt() == null ? 0 : p.getCreatedAt().toEpochMilli());
                if (current > version) { stale++; try { indexer.indexPost(id, false); repaired++; } catch (Exception e) { /* next run */ } }
            }
            if (docs.size() < batch) break;
        }
        // missing: a bounded look at the newest authoritative rows
        Slice<PostByIdEntity> recent = posts.findAll(CassandraPageRequest.first(Math.min(batch, 500)));
        Set<UUID> have = new HashSet<>(jdbc.queryForList("SELECT content_id FROM search_documents WHERE content_id IN (:ids)",
                Map.of("ids", recent.getContent().isEmpty() ? List.of(new UUID(0, 0)) : recent.getContent().stream().map(PostByIdEntity::getId).toList()), UUID.class));
        for (PostByIdEntity p : recent.getContent()) {
            if (have.contains(p.getId()) || indexer.contentTypeOf(p) == null || indexer.notIndexableReason(p) != null) continue;
            missing++;
            if (repaired < maxRepairs) { try { indexer.indexPost(p.getId(), false); repaired++; } catch (Exception e) { /* next run */ } }
        }
        int drift = gone + stale + missing;
        return new Drift(checked, gone, stale, missing, repaired, drift > Math.max(10, checked / 100));
    }
}
