package ak.dev.nibras.app.search.index;

import ak.dev.nibras.app.search.SearchProperties;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.stereotype.Component;

import java.util.UUID;

/**
 * Index maintenance consumers. Idempotent by construction (the indexer reads current state and the engine ignores older
 * versions), so redelivery and duplicates are harmless. Transient failures climb the retry ladder; after the last rung the
 * message goes to the DLQ with the reason (alert on its depth); an unreadable message is dropped (it can never succeed).
 */
@Slf4j
@Component
public class SearchIndexConsumer {

    private final SearchIndexer indexer;
    private final SearchSync sync;
    private final SearchProperties props;
    private final ObjectMapper mapper;
    private final MeterRegistry meters;
    private final ak.dev.nibras.app.search.enrich.EnrichmentPipeline enrichment;
    private final ak.dev.nibras.app.search.enrich.EnrichmentStore enrichmentStore;

    public SearchIndexConsumer(SearchIndexer indexer, SearchSync sync, SearchProperties props, ObjectMapper mapper, MeterRegistry meters,
                               ak.dev.nibras.app.search.enrich.EnrichmentPipeline enrichment, ak.dev.nibras.app.search.enrich.EnrichmentStore enrichmentStore) {
        this.indexer = indexer; this.sync = sync; this.props = props; this.mapper = mapper; this.meters = meters;
        this.enrichment = enrichment; this.enrichmentStore = enrichmentStore;
    }

    @RabbitListener(queues = SearchQueueConfig.INDEX_UPSERT, concurrency = "${nibras.search.index.consumers:2}")
    public void onUpsert(Message message) { handle(message, SearchQueueConfig.KEY_INDEX_UPSERT); }

    @RabbitListener(queues = SearchQueueConfig.INDEX_DELETE, concurrency = "1")
    public void onDelete(Message message) { handle(message, SearchQueueConfig.KEY_INDEX_DELETE); }

    /** After the item is searchable from caption and tags, queue the slow layers — only those that are enabled AND have an engine. */
    private void scheduleEnrichment(UUID id) {
        try {
            for (ak.dev.nibras.app.search.enrich.EnrichmentPipeline.Layer layer : ak.dev.nibras.app.search.enrich.EnrichmentPipeline.Layer.values()) {
                if (!enrichment.enabled(layer)) continue;
                var existing = enrichmentStore.layersOf("POST", id).get(layer.name());
                if (existing != null) continue;                          // already DONE / SKIPPED / FAILED / PENDING: do not re-queue on every edit
                enrichmentStore.markPending("POST", id, layer.name());
                String lang = enrichmentStore.layersOf("POST", id).containsKey("LANGUAGE") ? enrichmentStore.layersOf("POST", id).get("LANGUAGE").language() : null;
                sync.publishEnrich(SearchQueueConfig.KEY_ENRICH_PREFIX + layer.name().toLowerCase(java.util.Locale.ROOT), id, lang, 0);
            }
        } catch (Exception e) { log.debug("[SEARCH] could not queue enrichment for {}: {}", id, e.getMessage()); }
    }

    void handle(Message message, String key) {
        JsonNode n;
        UUID id;
        int attempt;
        try {
            n = mapper.readTree(message.getBody());
            id = UUID.fromString(n.path("id").asText());
            attempt = n.path("attempt").asInt(0);
        } catch (Exception bad) {
            log.warn("[SEARCH] dropping unreadable index message: {}", bad.getMessage());
            meters.counter("search.index.consumer", "outcome", "dropped").increment();
            return;
        }
        try {
            SearchIndexer.Outcome outcome = indexer.indexPost(id, false);   // for a delete event the post is gone / not indexable → de-indexed
            meters.counter("search.index.consumer", "outcome", "ok").increment();
            if (outcome == SearchIndexer.Outcome.INDEXED) scheduleEnrichment(id);
        } catch (Exception e) {
            int next = attempt + 1;
            if (next > Math.min(props.getIndex().getMaxRetries(), SearchQueueConfig.RETRY_MS.length)) {
                log.error("[SEARCH] index of {} failed {} times, sending to the DLQ: {}", id, attempt, e.getMessage());
                sync.publish(SearchQueueConfig.KEY_DEAD, id, "DEAD:" + e.getClass().getSimpleName(), attempt);
                meters.counter("search.index.consumer", "outcome", "dead").increment();
            } else {
                log.warn("[SEARCH] index of {} failed (attempt {}), retrying: {}", id, next, e.getMessage());
                sync.publish(SearchQueueConfig.retryKey(key, next), id, "RETRY", next);
                meters.counter("search.index.consumer", "outcome", "retry").increment();
            }
        }
    }
}
