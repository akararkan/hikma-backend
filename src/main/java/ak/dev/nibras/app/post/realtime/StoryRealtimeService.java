package ak.dev.nibras.app.post.realtime;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

@Slf4j
@Service
@RequiredArgsConstructor
public class StoryRealtimeService {

    private static final long SSE_TIMEOUT_MS   = 5 * 60 * 1_000L;
    private static final long HEARTBEAT_MS     = 25_000L;
    private static final UUID NO_VIEWER = new UUID(0L, 0L);

    private final Map<UUID, CopyOnWriteArrayList<SseEmitter>> topics = new ConcurrentHashMap<>();
    private final StoryRealtimePublisher   publisher;
    private final StoryRealtimeBroadcaster broadcaster;

    /** Who opened each emitter (PA-B): every event is re-checked against that viewer's access to the story. */
    private final Map<SseEmitter, UUID> viewerOf = new ConcurrentHashMap<>();

    /**
     * Per-event access check (PA-B, docs/privacy/PRIVATE_ACCOUNTS.md §12): (storyId, viewerId) → may this viewer still
     * see the story? Wired to {@code CassandraStoryService.canViewStory}; null (unit tests) = allow.
     */
    private java.util.function.BiPredicate<UUID, UUID> access;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setStoryService(@org.springframework.context.annotation.Lazy
                                ak.dev.nibras.app.post.cassandra.service.CassandraStoryService stories) {
        if (stories != null) this.access = stories::canViewStory;
    }

    /** Test hook / alternative wiring. */
    public void setAccess(java.util.function.BiPredicate<UUID, UUID> access) { this.access = access; }

    private boolean allowed(UUID storyId, UUID viewerId) {
        if (access == null) return true;
        try { return access.test(storyId, viewerId); }
        catch (Exception e) { return false; }                                        // fail closed
    }

    public SseEmitter subscribe(UUID storyId, UUID viewerId) {
        SseEmitter emitter = new SseEmitter(SSE_TIMEOUT_MS);
        if (viewerId != null) viewerOf.put(emitter, viewerId);

        topics.computeIfAbsent(storyId, id -> new CopyOnWriteArrayList<>()).add(emitter);

        Runnable cleanup = () -> {
            List<SseEmitter> list = topics.get(storyId);
            // Two-arg remove: between isEmpty() and remove another thread can
            // add a fresh emitter to this bucket; the conditional form only
            // unmaps the bucket if it is still the same (now-empty) instance.
            if (list != null) { list.remove(emitter); if (list.isEmpty()) topics.remove(storyId, list); }
            viewerOf.remove(emitter);
        };
        emitter.onCompletion(cleanup);
        emitter.onTimeout(cleanup);
        emitter.onError(e -> cleanup.run());

        try {
            emitter.send(SseEmitter.event().name("connected").data("{\"storyId\":\"" + storyId + "\"}"));
        } catch (IOException e) {
            emitter.completeWithError(e);
        }

        return emitter;
    }

    public void broadcast(UUID storyId, StoryRealtimeEvent event) {
        List<SseEmitter> emitters = topics.get(storyId);
        if (emitters == null || emitters.isEmpty()) return;

        String eventName = event.getEventType() == null
                ? "story-event" : event.getEventType().name().toLowerCase();
        // Access can change while a stream is open (unfollow, block, account went private, moderation hold): each
        // viewer is re-checked once per event and a viewer who lost access is disconnected instead of being sent it.
        Map<UUID, Boolean> decided = new java.util.HashMap<>();
        for (SseEmitter emitter : emitters) {
            UUID viewer = viewerOf.get(emitter);
            boolean ok = decided.computeIfAbsent(viewer == null ? NO_VIEWER : viewer,
                    v -> allowed(storyId, v == NO_VIEWER ? null : v));
            if (!ok) {
                emitters.remove(emitter);
                viewerOf.remove(emitter);
                try { emitter.complete(); } catch (Exception ignored) { /* already closed */ }
                continue;
            }
            try {
                emitter.send(SseEmitter.event().name(eventName).data(event));
            } catch (Exception e) {
                emitter.completeWithError(e);
            }
        }
    }

    /** Called by services — defers until afterCommit when inside a transaction. */
    public void broadcastEvent(UUID storyId, StoryRealtimeEvent event) {
        broadcaster.broadcast(storyId, event);
    }

    /**
     * One shared heartbeat tick for every open story-subscription emitter.
     * Replaces the previous per-connection {@code newSingleThreadScheduledExecutor}
     * which leaked a JVM thread per SSE client (10k connections → 10k threads → OOM).
     * Dead emitters are removed inline so a single bad connection can't accumulate.
     */
    /** Open story topics — ops SSE fleet visibility (operations.md §6.2). */
    public int topicCount() {
        return topics.size();
    }

    @Scheduled(fixedDelay = HEARTBEAT_MS)
    public void heartbeat() {
        if (topics.isEmpty()) return;
        topics.forEach((storyId, bucket) -> {
            for (SseEmitter emitter : bucket) {
                try {
                    emitter.send(SseEmitter.event().name("heartbeat").data("ping"));
                } catch (Exception e) {
                    bucket.remove(emitter);
                    if (bucket.isEmpty()) topics.remove(storyId, bucket);
                }
            }
        });
    }
}
