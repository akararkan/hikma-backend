package ak.dev.nibras.app.post.story;

import ak.dev.nibras.app.post.cassandra.entity.StoryByAuthorEntity;
import ak.dev.nibras.app.post.cassandra.repository.StoryByAuthorRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.cassandra.core.CassandraOperations;
import org.springframework.data.cassandra.core.InsertOptions;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * The tray index: authors that have at least one active story, so building a tray never scans every followed author's partition.
 * Each row lives as long as the author's longest-living story (per-insert TTL); a delete or an expiry that empties the author
 * removes it. Verified against the real partition on every tray read, so a stale row can only cost one empty read.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class StoryActiveIndex {

    private final StoryActiveAuthorRepository index;
    private final StoryByAuthorRepository stories;
    private final CassandraOperations ops;
    private final StoryPlaybackProperties props;

    public int bucketOf(UUID authorId) {
        return Math.floorMod(authorId.hashCode(), Math.max(1, props.getIndexBuckets()));
    }

    public List<Integer> allBuckets() {
        List<Integer> all = new ArrayList<>();
        for (int i = 0; i < Math.max(1, props.getIndexBuckets()); i++) all.add(i);
        return all;
    }

    /** Re-derives the author's index row from their real stories (called after a publish, a delete and by the backfill). */
    public void refresh(UUID authorId) {
        if (authorId == null) return;
        try {
            Instant now = Instant.now();
            Instant latest = null;
            Instant lastExpiry = null;
            for (StoryByAuthorEntity s : stories.activeStories(authorId)) {
                if (s.getExpiresAt() != null && !s.getExpiresAt().isAfter(now)) continue;
                if (latest == null || (s.getCreatedAt() != null && s.getCreatedAt().isAfter(latest))) latest = s.getCreatedAt();
                Instant exp = s.getExpiresAt() != null ? s.getExpiresAt() : now.plusSeconds(86_400);
                if (lastExpiry == null || exp.isAfter(lastExpiry)) lastExpiry = exp;
            }
            if (latest == null) {
                index.remove(bucketOf(authorId), authorId);
                return;
            }
            long ttl = Math.max(60L, lastExpiry.getEpochSecond() - now.getEpochSecond());
            ops.insert(StoryActiveAuthor.builder().bucket(bucketOf(authorId)).authorId(authorId).latestAt(latest).build(),
                    InsertOptions.builder().ttl((int) Math.min(ttl, Integer.MAX_VALUE)).build());
        } catch (RuntimeException e) {
            log.warn("[STORY-INDEX] refresh of {} failed: {}", authorId, e.getMessage());
        }
    }

    /** Every author that currently has an index row, with the time of their newest story. */
    public java.util.Map<UUID, Instant> activeAuthors() {
        java.util.Map<UUID, Instant> out = new java.util.HashMap<>();
        for (StoryActiveAuthor a : index.inBuckets(allBuckets())) out.put(a.getAuthorId(), a.getLatestAt());
        return out;
    }

    /** One pass over the existing stories (created before the index existed). Safe to run repeatedly. */
    public int backfill() {
        int n = 0;
        try {
            for (UUID author : ops.getCqlOperations().queryForList("SELECT DISTINCT author_id FROM stories_by_author", UUID.class)) {
                refresh(author);
                n++;
            }
        } catch (RuntimeException e) {
            log.warn("[STORY-INDEX] backfill stopped: {}", e.getMessage());
        }
        return n;
    }
}
