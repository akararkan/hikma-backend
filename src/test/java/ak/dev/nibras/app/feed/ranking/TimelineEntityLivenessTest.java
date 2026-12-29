package ak.dev.nibras.app.feed.ranking;

import ak.dev.nibras.app.post.cassandra.entity.FeedByUserEntity;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Research papers and questions fanned into followers' feed_by_user rows outlive a delete / unpublish / moderation hold
 * (30-day TTL, served from the stored copy), so the timeline drops the rows whose entity is no longer live — and keeps
 * every row when the lookup itself failed.
 */
class TimelineEntityLivenessTest {

    private static FeedByUserEntity row(String entityType) {
        return FeedByUserEntity.builder().postId(UUID.randomUUID()).authorId(UUID.randomUUID()).entityType(entityType).build();
    }

    private static Map<String, Object> live(boolean yes) {
        return Map.of("r", 0L, "c", 0L, "s", 0L, "sh", 0L, "v", 0L, "t", -1, "live", yes);
    }

    @Test
    @DisplayName("an unpublished, held or deleted paper / question is dropped; a live one stays")
    void dropsWhatIsNoLongerLive() {
        FeedByUserEntity published = row("RESEARCH"), unpublished = row("RESEARCH"), deleted = row("QUESTION");
        Set<UUID> gone = FeedPipeline.goneEntityRows(List.of(published, unpublished, deleted),
                Map.of(published.getPostId(), live(true), unpublished.getPostId(), live(false)));   // deleted: no row at all
        assertEquals(Set.of(unpublished.getPostId(), deleted.getPostId()), gone);
    }

    @Test
    @DisplayName("a failed lookup drops nothing (fail open)")
    void failedLookupKeepsEveryRow() {
        assertTrue(FeedPipeline.goneEntityRows(List.of(row("RESEARCH"), row("QUESTION")), null).isEmpty());
    }

    @Test
    @DisplayName("ordinary post rows are never judged by the entity lookup")
    void postsAreLeftAlone() {
        assertTrue(FeedPipeline.goneEntityRows(List.of(row("POST"), row(null)), Map.of()).isEmpty());
    }
}
