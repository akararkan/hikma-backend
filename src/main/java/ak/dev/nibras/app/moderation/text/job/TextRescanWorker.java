package ak.dev.nibras.app.moderation.text.job;

import ak.dev.nibras.app.moderation.text.service.TextModMetrics;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.util.UUID;

/**
 * Drains {@code irc.queue.modtext.rescan}. A message it cannot read is dropped (counted); a failure inside a rescan is swallowed and counted too:
 * the decision stays open and the nightly sweep sends it again, so there is no retry storm against a model that is down.
 */
@Slf4j
@Component
public class TextRescanWorker {

    private final TextRescanService rescan;
    private final ObjectMapper mapper;
    private final TextModMetrics metrics;

    public TextRescanWorker(TextRescanService rescan, ObjectMapper mapper, TextModMetrics metrics) {
        this.rescan = rescan;
        this.mapper = mapper;
        this.metrics = metrics;
    }

    @RabbitListener(queues = TextRescanQueueConfig.QUEUE)
    public void onMessage(Message message) {
        try {
            JsonNode n = mapper.readTree(new String(message.getBody(), StandardCharsets.UTF_8));
            UUID id = UUID.fromString(n.path("decisionId").asText());
            rescan.rescan(id);
        } catch (IllegalArgumentException | java.io.IOException e) {
            metrics.count("rescan.bad_message");
        } catch (RuntimeException e) {
            metrics.count("rescan.failed");
            log.warn("[MODTEXT] a rescan failed ({})", e.getClass().getSimpleName());
        }
    }
}
