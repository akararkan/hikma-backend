package ak.dev.nibras.app.guest.events;

import ak.dev.nibras.app.guest.project.GuestProjectionStore;
import ak.dev.nibras.app.guest.project.GuestProjector;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Applies a purge within seconds: hides the projected rows ({@code visible=false}), re-projects what is still eligible (so an approval or a
 * switch turned back on restores), and asks the CDN to drop the surrogate keys. Idempotent. Failures climb the retry ladder, then the DLQ.
 */
@Slf4j
@Component
public class GuestPurgeConsumer {

    private final GuestProjectionStore store;
    private final GuestProjector projector;
    private final CdnPurgeClient cdn;
    private final RabbitGuestPurgePublisher publisher;
    private final ObjectMapper mapper;
    private final String key;

    public GuestPurgeConsumer(GuestProjectionStore store, GuestProjector projector, CdnPurgeClient cdn, RabbitGuestPurgePublisher publisher,
                              ObjectMapper mapper, @Qualifier("guestPurgeKey") String key) {
        this.store = store; this.projector = projector; this.cdn = cdn; this.publisher = publisher; this.mapper = mapper; this.key = key;
    }

    @RabbitListener(queues = "#{@guestPurgeQueueName}", concurrency = "1")
    public void onMessage(Message message) {
        String type;
        UUID id;
        int attempt;
        try {
            JsonNode n = mapper.readTree(message.getBody());
            type = n.path("type").asText();
            id = UUID.fromString(n.path("id").asText());
            attempt = n.path("attempt").asInt(0);
        } catch (Exception bad) {
            log.warn("[GUEST] dropping an unreadable purge message");
            return;
        }
        try {
            apply(type, id);
        } catch (Exception e) {
            int next = attempt + 1;
            try {
                if (next > GuestPurgeQueueConfig.RETRY_MS.length) {
                    log.error("[GUEST] purge failed {} times, sending to the DLQ: {}", attempt, e.getClass().getSimpleName());
                    publisher.sendRaw(key + ".dead", type, id, attempt);
                } else {
                    log.warn("[GUEST] purge failed (attempt {}), retrying: {}", next, e.getClass().getSimpleName());
                    publisher.sendRaw(GuestPurgeQueueConfig.retryKey(key, next), type, id, next);
                }
            } catch (Exception again) {
                throw new IllegalStateException("purge retry not published");        // the broker redelivers
            }
        }
    }

    /** Public for tests. */
    public void apply(String type, UUID id) {
        List<String> keys = new ArrayList<>();
        switch (type) {
            case "post" -> {
                store.hidePost(id);                      // gone from guests at once ...
                projector.project(id);                   // ... and back only if it is still eligible
                keys.add("post:" + id);
            }
            case "user" -> {
                if (store.authorIsGuestVisible(id)) {
                    for (UUID post : store.postsOfAuthor(id, 200)) projector.project(post);   // visible again (or only the search switch changed)
                } else {
                    store.hideAuthor(id);
                }
                keys.add("user:" + id);
            }
            case "asset" -> {
                for (UUID post : store.postsOfAsset(id)) {
                    store.hidePost(post);
                    projector.project(post);
                    keys.add("post:" + post);
                }
            }
            default -> log.warn("[GUEST] unknown purge type");
        }
        if (!keys.isEmpty()) cdn.purge(keys);
    }
}
