package ak.dev.nibras.app.search.index;

import ak.dev.nibras.app.search.SearchProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/**
 * The producer side of index maintenance: "this post changed, re-evaluate it". Content services call
 * {@link #contentChanged} after create, edit, delete, publish, reject and visibility changes; moderation calls it when an
 * asset is approved or held. The consumer re-reads the authoritative state, so the message carries only an id.
 *
 * <p>Never throws and never blocks the caller. If RabbitMQ is unreachable the work is done on an async thread instead — the
 * nightly reconciliation is the last safety net, but a broker outage must not make search stale.</p>
 */
@Slf4j
@Component
public class SearchSync {

    public static final String EXCHANGE = "irc.topic.exchange";

    private final RabbitTemplate rabbit;
    private final ObjectMapper mapper;
    private final SearchProperties props;
    private final SearchIndexer indexer;
    private final MeterRegistry meters;
    @Value("${nibras.search.index.transport:queue}")
    private String transport;

    public SearchSync(RabbitTemplate rabbit, ObjectMapper mapper, SearchProperties props, SearchIndexer indexer, MeterRegistry meters) {
        this.rabbit = rabbit; this.mapper = mapper; this.props = props; this.indexer = indexer; this.meters = meters;
    }

    public void contentChanged(UUID postId, String reason) {
        if (!props.isEnabled() || postId == null) return;
        if ("direct".equalsIgnoreCase(transport)) { direct(postId); return; }
        try {
            publish(SearchQueueConfig.KEY_INDEX_UPSERT, postId, reason, 0);
            meters.counter("search.sync", "transport", "queue").increment();
        } catch (Exception e) {
            log.warn("[SEARCH] queue publish failed for {} ({}), indexing directly: {}", postId, reason, e.getMessage());
            direct(postId);
        }
    }

    public void contentDeleted(UUID postId) {
        if (!props.isEnabled() || postId == null) return;
        try { publish(SearchQueueConfig.KEY_INDEX_DELETE, postId, "DELETED", 0); }
        catch (Exception e) { directDelete(postId); }
    }

    public void publish(String key, UUID postId, String reason, int attempt) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("type", "POST");
        body.put("id", postId.toString());
        body.put("reason", reason);
        body.put("attempt", attempt);
        body.put("ts", System.currentTimeMillis());
        try {
            MessageProperties mp = new MessageProperties();
            mp.setContentType("application/json");
            mp.setDeliveryMode(org.springframework.amqp.core.MessageDeliveryMode.PERSISTENT);
            rabbit.send(EXCHANGE, key, new Message(mapper.writeValueAsBytes(body), mp));
        } catch (RuntimeException e) { throw e; }
        catch (Exception e) { throw new IllegalStateException(e); }
    }

    /** Enrichment lane message: carries the content language the quality gates need. */
    public void publishEnrich(String key, UUID postId, String language, int attempt) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("type", "POST"); body.put("id", postId.toString()); body.put("language", language); body.put("attempt", attempt); body.put("ts", System.currentTimeMillis());
        try {
            MessageProperties mp = new MessageProperties();
            mp.setContentType("application/json");
            rabbit.send(EXCHANGE, key, new Message(mapper.writeValueAsBytes(body), mp));
        } catch (RuntimeException e) { throw e; } catch (Exception e) { throw new IllegalStateException(e); }
    }

    @Async
    public void direct(UUID postId) {
        try { indexer.indexPost(postId, false); }
        catch (Exception e) { log.warn("[SEARCH] direct index of {} failed: {}", postId, e.getMessage()); }
    }

    @Async
    public void directDelete(UUID postId) {
        try { indexer.indexPost(postId, false); } catch (Exception e) { log.warn("[SEARCH] direct de-index of {} failed: {}", postId, e.getMessage()); }
    }

    static String text(byte[] body) { return new String(body, StandardCharsets.UTF_8); }
}
