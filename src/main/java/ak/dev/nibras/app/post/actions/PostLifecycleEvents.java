package ak.dev.nibras.app.post.actions;

import ak.dev.nibras.app.post.cassandra.realtime.FeedRealtimePublisher;
import ak.dev.nibras.app.post.realtime.PostRealtimeEvent;
import ak.dev.nibras.app.post.realtime.PostRealtimeEventType;
import ak.dev.nibras.app.post.realtime.PostRealtimePublisher;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/**
 * POST_UPDATED / POST_DELETED / POST_RESTORED, cluster-wide (Redis pub/sub, so every app instance's open post streams hear
 * it) and on the owner's per-user stream (the same SSE the feed and notifications use). The events carry the post id and the
 * version only, NEVER text: a client that cares reloads the post through the normal read path, which applies every gate.
 * Best-effort: a failed broadcast never fails the action.
 */
@Slf4j
@Component
public class PostLifecycleEvents {

    @Autowired(required = false) private PostRealtimePublisher postStream;
    @Autowired(required = false) private FeedRealtimePublisher userStream;

    public void updated(UUID postId, UUID authorId, Long version) { send(PostRealtimeEventType.POST_UPDATED, postId, authorId, version); }

    public void deleted(UUID postId, UUID authorId, Long version) { send(PostRealtimeEventType.POST_DELETED, postId, authorId, version); }

    public void restored(UUID postId, UUID authorId, Long version) { send(PostRealtimeEventType.POST_RESTORED, postId, authorId, version); }

    private void send(PostRealtimeEventType type, UUID postId, UUID authorId, Long version) {
        if (postStream != null) {
            try {
                postStream.publish(postId, PostRealtimeEvent.builder().eventType(type).postId(postId).actorId(authorId).version(version).build());
            } catch (Exception e) {
                log.debug("[POST-EVENTS] {} on the post stream failed for {} ({})", type, postId, e.getClass().getSimpleName());
            }
        }
        if (userStream != null && authorId != null) {
            try {
                Map<String, Object> payload = new LinkedHashMap<>();
                payload.put("event", type.name());
                payload.put("postId", postId.toString());
                if (version != null) payload.put("version", version);
                userStream.publishToUser(authorId, payload);
            } catch (Exception e) {
                log.debug("[POST-EVENTS] {} on the owner stream failed for {} ({})", type, postId, e.getClass().getSimpleName());
            }
        }
    }
}
