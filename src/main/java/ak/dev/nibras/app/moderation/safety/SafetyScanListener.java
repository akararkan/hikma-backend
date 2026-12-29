package ak.dev.nibras.app.moderation.safety;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.stereotype.Component;

/**
 * Single, low-concurrency consumer of the ShieldGemma lane (prefetch 1). It starts only when the layer is enabled.
 *
 * <p>Failure policy: every failure is converted to "retry with back-off, then DLQ" — a message is never dropped on
 * an error, and the item stays hidden / undecided meanwhile (spec rule 1). A body that cannot be parsed is the only
 * thing dropped (it would never parse on a second try).</p>
 */
@Slf4j
@Component
public class SafetyScanListener {

    private final SafetyScanService service;
    private final SafetyScanPublisher publisher;
    private final ObjectMapper mapper;

    public SafetyScanListener(SafetyScanService service, SafetyScanPublisher publisher, ObjectMapper mapper) {
        this.service = service;
        this.publisher = publisher;
        this.mapper = mapper.copy().configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);
    }

    @RabbitListener(queues = SafetyQueueConfig.SCAN_QUEUE, containerFactory = "safetyListenerContainerFactory",
            autoStartup = "${nibras.moderation.shieldgemma.enabled:false}")
    public void onScan(Message message) {
        SafetyScanMessage m;
        try {
            m = mapper.readValue(message.getBody(), SafetyScanMessage.class);
        } catch (java.io.IOException bad) {
            log.warn("[SAFETY] dropping unreadable scan message: {}", bad.getMessage());
            return;
        }
        if (m.assetId() == null) return;
        try {
            service.scan(m);
        } catch (SafetyRetryException retry) {
            requeue(m, retry.getMessage());
        } catch (Exception e) {
            log.warn("[SAFETY] scan of {} failed ({}): {}", m.assetId(), e.getClass().getSimpleName(), e.getMessage());
            requeue(m, e.getClass().getSimpleName());
        }
    }

    private void requeue(SafetyScanMessage m, String reason) {
        boolean again = publisher.retryOrDead(m, reason);
        if (!again) service.onExhausted(m.assetId(), reason);
    }
}
