package ak.dev.nibras.app.post.story;

import ak.dev.nibras.app.chat.service.ChatSettingsService;
import ak.dev.nibras.app.common.cache.RateLimiter;
import ak.dev.nibras.app.common.exception.BadRequestException;
import ak.dev.nibras.app.post.cassandra.entity.StoryByAuthorEntity;
import ak.dev.nibras.app.post.cassandra.entity.StoryLookupEntity;
import ak.dev.nibras.app.post.cassandra.entity.StoryViewEntity;
import ak.dev.nibras.app.post.cassandra.repository.StoryLookupRepository;
import ak.dev.nibras.app.post.cassandra.service.CassandraStoryService;
import ak.dev.nibras.app.post.realtime.StoryRealtimeEvent;
import ak.dev.nibras.app.post.realtime.StoryRealtimeEventType;
import ak.dev.nibras.app.post.realtime.StoryRealtimePublisher;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.cassandra.core.CassandraOperations;
import org.springframework.data.cassandra.core.EntityWriteResult;
import org.springframework.data.cassandra.core.InsertOptions;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * Seen tracking (docs/stories/STORY_PLAYBACK.md §4): a story is marked seen once per viewer; the first time it also lands in the
 * author's viewers list, unless the viewer turned read receipts off. Idempotent and batched, so the viewer can resend freely.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class StorySeenService {

    private final StoryLookupRepository lookup;
    private final CassandraOperations ops;
    private final CassandraStoryService storyService;
    private final ChatSettingsService chatSettings;
    private final StoryTrayCache cache;
    private final RateLimiter rateLimiter;
    private final StoryPlaybackProperties props;
    private final StoryRealtimePublisher realtime;

    public StoryDtos.SeenResult markSeen(UUID viewer, Collection<UUID> storyIds) {
        if (storyIds == null || storyIds.isEmpty()) throw new BadRequestException("storyIds is required.", "STORY_SEEN_EMPTY");
        Set<UUID> ids = new LinkedHashSet<>(storyIds);
        ids.remove(null);
        if (ids.size() > props.getSeenBatchMax()) {
            throw new BadRequestException("At most " + props.getSeenBatchMax() + " stories per call.", "STORY_SEEN_TOO_MANY");
        }
        rateLimiter.check("story-seen", viewer, 120, Duration.ofMinutes(1));

        boolean receipts = true;
        try { receipts = chatSettings.readReceiptsEnabled(viewer); } catch (RuntimeException e) { log.debug("[STORY-SEEN] receipts lookup: {}", e.getMessage()); }

        int newly = 0;
        Instant now = Instant.now();
        for (UUID id : ids) {
            StoryLookupEntity meta = lookup.findById(id).orElse(null);
            if (meta == null || meta.getAuthorId() == null || viewer.equals(meta.getAuthorId())) continue;
            if (meta.getExpiresAt() != null && !meta.getExpiresAt().isAfter(now)) continue;
            if (!storyService.canViewStory(id, viewer)) continue;

            int ttl = remaining(meta.getExpiresAt(), now) + 3_600;
            EntityWriteResult<StorySeen> r = ops.insert(StorySeen.builder()
                            .viewerId(viewer).storyId(id).authorId(meta.getAuthorId()).seenAt(now).build(),
                    InsertOptions.builder().withIfNotExists().ttl(ttl).build());
            if (!r.wasApplied()) continue;                               // seen before: nothing else to do
            newly++;
            if (receipts) {
                ops.insert(StoryViewEntity.builder().storyId(id).viewedAt(now).viewerId(viewer).build(),
                        InsertOptions.builder().ttl(remaining(meta.getExpiresAt(), now)).build());
                publish(meta, viewer, id);
            }
        }
        if (newly > 0) cache.invalidate(viewer);
        return new StoryDtos.SeenResult(ids.size(), newly, newly > 0);
    }

    /** Marks every story of {@code author} that the viewer may see as seen (safety net when a person's last item ends). */
    public StoryDtos.SeenResult markAuthorSeen(UUID viewer, UUID author) {
        List<UUID> ids = storyService.activeStoriesFor(author, viewer).stream().map(StoryByAuthorEntity::getStoryId).toList();
        if (ids.isEmpty()) return new StoryDtos.SeenResult(0, 0, false);
        return markSeen(viewer, ids.size() > props.getSeenBatchMax() ? ids.subList(0, props.getSeenBatchMax()) : ids);
    }

    private void publish(StoryLookupEntity meta, UUID viewer, UUID storyId) {
        try {
            realtime.publish(storyId, StoryRealtimeEvent.builder().eventType(StoryRealtimeEventType.STORY_VIEWED).storyId(storyId)
                    .actorId(viewer).build());
        } catch (RuntimeException e) {
            log.debug("[STORY-SEEN] realtime skipped: {}", e.getMessage());
        }
    }

    static int remaining(Instant expiresAt, Instant now) {
        if (expiresAt == null) return 86_400;
        long s = expiresAt.getEpochSecond() - now.getEpochSecond();
        return (int) Math.max(1L, Math.min(Integer.MAX_VALUE, s));
    }
}
