package ak.dev.nibras.app.search.enrich;

import ak.dev.nibras.app.search.SearchProperties;
import ak.dev.nibras.app.search.index.SearchQueueConfig;
import ak.dev.nibras.app.search.index.SearchSync;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.stereotype.Component;

import java.util.UUID;

/** OCR and ASR lanes: low priority, bounded concurrency (1), idempotent. After a layer finishes the item is re-indexed so the new text becomes searchable. */
@Slf4j
@Component
public class EnrichmentConsumer {

    private final EnrichmentPipeline pipeline;
    private final SearchSync sync;
    private final ObjectMapper mapper;
    private final SearchProperties props;

    public EnrichmentConsumer(EnrichmentPipeline pipeline, SearchSync sync, ObjectMapper mapper, SearchProperties props) {
        this.pipeline = pipeline; this.sync = sync; this.mapper = mapper; this.props = props;
    }

    @RabbitListener(queues = SearchQueueConfig.ENRICH_OCR, concurrency = "1")
    public void onOcr(Message m) { handle(m, EnrichmentPipeline.Layer.OCR, SearchQueueConfig.KEY_ENRICH_PREFIX + "ocr"); }

    @RabbitListener(queues = SearchQueueConfig.ENRICH_ASR, concurrency = "1")
    public void onAsr(Message m) { handle(m, EnrichmentPipeline.Layer.ASR, SearchQueueConfig.KEY_ENRICH_PREFIX + "asr"); }

    void handle(Message m, EnrichmentPipeline.Layer layer, String key) {
        try {
            JsonNode n = mapper.readTree(m.getBody());
            UUID id = UUID.fromString(n.path("id").asText());
            int attempt = n.path("attempt").asInt(0);
            String state = pipeline.run(layer, n.path("type").asText("POST"), id, n.path("language").isNull() ? null : n.path("language").asText(null));
            if ("FAILED".equals(state) && attempt + 1 < props.getEnrichment().getMaxAttempts()) {
                sync.publish(SearchQueueConfig.retryKey(key, attempt + 1), id, "RETRY", attempt + 1);
            } else if (!"ABSENT".equals(state)) {
                sync.contentChanged(id, "ENRICHED");
            }
        } catch (Exception bad) {
            log.warn("[SEARCH] dropping unreadable enrichment message: {}", bad.getMessage());
        }
    }
}
