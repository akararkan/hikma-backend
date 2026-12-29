package ak.dev.nibras.app.feed.reels.viewer;

import ak.dev.nibras.app.post.cassandra.entity.SaveByUserEntity;
import ak.dev.nibras.app.post.cassandra.entity.SaveLookupEntity;
import ak.dev.nibras.app.post.cassandra.repository.SaveLookupRepository;
import ak.dev.nibras.app.post.cassandra.service.CassandraSaveService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.cassandra.core.cql.CqlOperations;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.*;

/**
 * Save collections (spec §5.6 "Add to a collection", P2) for every saved post, reels included.
 *
 * <p>The items already carry their collection on the Cassandra save rows ({@code collection_name} on
 * {@code saves_by_user} and {@code saves_by_post_user}); the PostgreSQL registry {@code save_collections} (migration 023)
 * lets a collection exist while empty and keeps names unique per user, case-insensitively. Moving an item rewrites
 * {@code collection_name} on both rows in place — no unsave/re-save, so counters, activity and notifications are not
 * touched. {@code null} is the default "All saved" bucket.</p>
 */
@Slf4j
@Service
public class SaveCollectionService {

    /** Bound on the partition scan used for counts and renames (a user's saves, newest first). */
    static final int MAX_SCAN = 5_000;
    static final int MAX_NAME = 64;
    static final int MAX_COLLECTIONS = 100;

    private final NamedParameterJdbcTemplate jdbc;
    private final CassandraSaveService saves;
    private final SaveLookupRepository lookup;
    private final CqlOperations cql;

    public SaveCollectionService(NamedParameterJdbcTemplate jdbc, CassandraSaveService saves, SaveLookupRepository lookup,
                                 CqlOperations cql) {
        this.jdbc = jdbc; this.saves = saves; this.lookup = lookup; this.cql = cql;
    }

    public record CollectionInfo(String name, long count, UUID coverPostId, Instant updatedAt) { }

    /** A valid collection name, or {@code null} for the default bucket; throws on an invalid one. */
    public static String normalize(String raw) {
        if (raw == null) return null;
        String n = DisplayNames.sanitize(raw, MAX_NAME, false);
        if (n == null) n = "";
        n = n.strip();
        if (n.isEmpty()) {
            if (raw.isBlank()) return null;
            throw new ReelViewerException(HttpStatus.BAD_REQUEST, "COLLECTION_NAME_INVALID", "Give the collection a name.");
        }
        if (n.codePointCount(0, n.length()) > MAX_NAME) n = n.substring(0, n.offsetByCodePoints(0, MAX_NAME));
        return n;
    }

    // ── registry ─────────────────────────────────────────────────────────

    public List<CollectionInfo> list(UUID user) {
        Map<String, String> display = registry(user);                       // lower → display
        Map<String, long[]> counts = new HashMap<>();                         // lower → {count}
        Map<String, UUID> cover = new HashMap<>();
        Map<String, Instant> latest = new HashMap<>();
        long all = 0;
        UUID allCover = null;
        Instant allLatest = null;
        for (SaveByUserEntity row : scan(user)) {
            all++;
            if (allCover == null) { allCover = row.getPostId(); allLatest = row.getCreatedAt(); }
            String c = row.getCollectionName();
            if (c == null || c.isBlank()) continue;
            String k = c.toLowerCase(Locale.ROOT);
            counts.computeIfAbsent(k, x -> new long[1])[0]++;
            cover.putIfAbsent(k, row.getPostId());
            latest.putIfAbsent(k, row.getCreatedAt());
            display.putIfAbsent(k, c);                                        // legacy names saved before the registry
        }
        List<CollectionInfo> out = new ArrayList<>();
        out.add(new CollectionInfo(null, all, allCover, allLatest));
        List<String> keys = new ArrayList<>(display.keySet());
        keys.sort(Comparator.comparing((String k) -> latest.getOrDefault(k, Instant.EPOCH)).reversed().thenComparing(k -> k));
        for (String k : keys) {
            long[] n = counts.get(k);
            out.add(new CollectionInfo(display.get(k), n == null ? 0 : n[0], cover.get(k), latest.get(k)));
        }
        return out;
    }

    public CollectionInfo create(UUID user, String rawName) {
        String name = normalize(rawName);
        if (name == null) throw new ReelViewerException(HttpStatus.BAD_REQUEST, "COLLECTION_NAME_INVALID", "Give the collection a name.");
        if (registry(user).size() >= MAX_COLLECTIONS) {
            throw new ReelViewerException(HttpStatus.CONFLICT, "COLLECTION_LIMIT", "You can have up to " + MAX_COLLECTIONS + " collections.");
        }
        // ON CONFLICT instead of catching the unique violation: a failed statement would abort a surrounding transaction
        int n = jdbc.update("INSERT INTO save_collections (user_id, name) VALUES (:u, :n) ON CONFLICT DO NOTHING",
                new MapSqlParameterSource().addValue("u", user).addValue("n", name));
        if (n == 0) throw new ReelViewerException(HttpStatus.CONFLICT, "COLLECTION_EXISTS", "You already have a collection with that name.");
        return new CollectionInfo(name, 0, null, Instant.now());
    }

    /** Idempotent registration (saving into a new name creates it). */
    public void ensure(UUID user, String name) {
        if (name == null) return;
        jdbc.update("""
                INSERT INTO save_collections (user_id, name) SELECT :u, :n
                 WHERE NOT EXISTS (SELECT 1 FROM save_collections WHERE user_id = :u AND lower(name) = lower(:n))
                """, new MapSqlParameterSource().addValue("u", user).addValue("n", name));
    }

    public CollectionInfo rename(UUID user, String from, String rawTo) {
        String old = normalize(from);
        String to = normalize(rawTo);
        if (old == null || to == null) throw new ReelViewerException(HttpStatus.BAD_REQUEST, "COLLECTION_NAME_INVALID", "Give the collection a name.");
        boolean known = registry(user).containsKey(old.toLowerCase(Locale.ROOT));
        if (!old.equalsIgnoreCase(to) && registry(user).containsKey(to.toLowerCase(Locale.ROOT))) {
            throw new ReelViewerException(HttpStatus.CONFLICT, "COLLECTION_EXISTS", "You already have a collection with that name.");
        }
        long moved = 0;
        for (SaveByUserEntity row : scan(user)) {
            if (row.getCollectionName() != null && row.getCollectionName().equalsIgnoreCase(old)) {
                writeCollection(user, row.getPostId(), row.getCreatedAt(), to);
                moved++;
            }
        }
        if (!known && moved == 0) throw notFound();
        jdbc.update("DELETE FROM save_collections WHERE user_id = :u AND lower(name) = lower(:n)",
                new MapSqlParameterSource().addValue("u", user).addValue("n", old));
        ensure(user, to);
        return new CollectionInfo(to, moved, null, Instant.now());
    }

    /** Delete a collection; its items go back to "All saved" unless {@code deleteItems} (then they are unsaved). */
    public void delete(UUID user, String rawName, boolean deleteItems) {
        String name = normalize(rawName);
        if (name == null) throw new ReelViewerException(HttpStatus.BAD_REQUEST, "COLLECTION_NAME_INVALID", "The default collection can't be deleted.");
        for (SaveByUserEntity row : scan(user)) {
            if (row.getCollectionName() == null || !row.getCollectionName().equalsIgnoreCase(name)) continue;
            if (deleteItems) {
                try { if (saves.isSaved(row.getPostId(), user)) saves.toggleSave(row.getPostId(), user, null); }
                catch (Exception e) { log.debug("[COLLECTIONS] unsave {} failed: {}", row.getPostId(), e.getMessage()); }
            } else {
                writeCollection(user, row.getPostId(), row.getCreatedAt(), null);
            }
        }
        jdbc.update("DELETE FROM save_collections WHERE user_id = :u AND lower(name) = lower(:n)",
                new MapSqlParameterSource().addValue("u", user).addValue("n", name));
    }

    // ── items ────────────────────────────────────────────────────────────

    /** The collection a saved post sits in ({@code null}: default bucket or not saved). */
    public String collectionOf(UUID user, UUID postId) {
        try { return lookup.find(postId, user).map(SaveLookupEntity::getCollectionName).filter(c -> !c.isBlank()).orElse(null); }
        catch (Exception e) { return null; }
    }

    /** Moves an already-saved post into {@code collection} (null = "All saved"); 404 when it isn't saved. */
    public void move(UUID user, UUID postId, String rawCollection) {
        String name = normalize(rawCollection);
        SaveLookupEntity row = lookup.find(postId, user).orElseThrow(() ->
                new ReelViewerException(HttpStatus.NOT_FOUND, "NOT_SAVED", "Save it first."));
        ensure(user, name);
        writeCollection(user, postId, row.getCreatedAt(), name);
    }

    /** Saved rows of one collection (null = all), newest first, after {@code cursor}. */
    public List<SaveByUserEntity> items(UUID user, String rawName, boolean all, Instant cursor, int limit) {
        String name = all ? null : normalize(rawName);
        int size = Math.max(1, Math.min(limit, 50));
        List<SaveByUserEntity> out = new ArrayList<>(size);
        Instant after = cursor;
        int scanned = 0;
        while (out.size() < size && scanned < MAX_SCAN) {
            List<SaveByUserEntity> page = after == null ? saves.savesForUser(user, 200) : saves.savesForUserAfter(user, after, 200);
            if (page.isEmpty()) break;
            for (SaveByUserEntity r : page) {
                scanned++;
                after = r.getCreatedAt();
                if (all || (r.getCollectionName() != null && r.getCollectionName().equalsIgnoreCase(name))) {
                    out.add(r);
                    if (out.size() == size) break;
                }
            }
            if (page.size() < 200) break;
        }
        return out;
    }

    /** Account erasure: the registry rows (the save rows go with the user's saves). */
    public void erase(UUID user) {
        jdbc.update("DELETE FROM save_collections WHERE user_id = :u", new MapSqlParameterSource("u", user));
    }

    // ── helpers ──────────────────────────────────────────────────────────

    private Map<String, String> registry(UUID user) {
        Map<String, String> out = new LinkedHashMap<>();
        jdbc.query("SELECT name FROM save_collections WHERE user_id = :u ORDER BY updated_at DESC",
                new MapSqlParameterSource("u", user), rs -> { String n = rs.getString(1); out.put(n.toLowerCase(Locale.ROOT), n); });
        return out;
    }

    private List<SaveByUserEntity> scan(UUID user) {
        List<SaveByUserEntity> out = new ArrayList<>();
        Instant after = null;
        while (out.size() < MAX_SCAN) {
            List<SaveByUserEntity> page = after == null ? saves.savesForUser(user, 500) : saves.savesForUserAfter(user, after, 500);
            if (page.isEmpty()) break;
            out.addAll(page);
            after = page.get(page.size() - 1).getCreatedAt();
            if (page.size() < 500) break;
        }
        return out;
    }

    private void writeCollection(UUID user, UUID postId, Instant createdAt, String name) {
        cql.execute("UPDATE saves_by_post_user SET collection_name = ? WHERE post_id = ? AND user_id = ?", name, postId, user);
        if (createdAt != null) {
            cql.execute("UPDATE saves_by_user SET collection_name = ? WHERE user_id = ? AND created_at = ? AND post_id = ?",
                    name, user, createdAt, postId);
        }
    }

    private static ReelViewerException notFound() {
        return new ReelViewerException(HttpStatus.NOT_FOUND, "COLLECTION_NOT_FOUND", "That collection doesn't exist.");
    }
}
