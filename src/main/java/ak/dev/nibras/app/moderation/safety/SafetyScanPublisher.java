package ak.dev.nibras.app.moderation.safety;

import ak.dev.nibras.app.rabbitmq.constants.RabbitMQConstants;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageBuilder;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.UUID;

/**
 * Publishes to the ShieldGemma lane. Never throws and waits for the surrounding transaction to commit — a failed
 * publish leaves the row PENDING and {@link SafetySweeper} re-publishes it (the queue is the fast path, the database
 * is the truth). Retries go to TTL queues with growing delays; exhausted work goes to the DLQ.
 */
@Slf4j
@Component
public class SafetyScanPublisher {

    private final RabbitTemplate rabbit;
    private final ObjectMapper mapper;
    private final ShieldGemmaProperties props;
    private final MeterRegistry meters;

    public SafetyScanPublisher(RabbitTemplate rabbit, ObjectMapper mapper, ShieldGemmaProperties props, MeterRegistry meters) {
        this.rabbit = rabbit; this.mapper = mapper; this.props = props; this.meters = meters;
    }

    public void publishScan(UUID assetId, boolean recheck, boolean highPriority) {
        send(SafetyQueueConfig.SCAN_KEY, new SafetyScanMessage(assetId, 1, recheck), highPriority ? 8 : 0, "scan");
    }

    /** @return true when re-queued, false when attempts are exhausted and the message went to the DLQ. */
    public boolean retryOrDead(SafetyScanMessage m, String reason) {
        int attempt = m.attempt();
        int[] backoff = props.getQueue().getBackoffSeconds();
        if (attempt >= props.getQueue().getMaxAttempts() || attempt > backoff.length) {
            send(SafetyQueueConfig.DEAD_KEY, m, 0, "dead");
            meters.counter("safety.scan.dead", "reason", shortReason(reason)).increment();
            return false;
        }
        send(SafetyQueueConfig.RETRY_KEY_PREFIX + attempt, new SafetyScanMessage(m.assetId(), attempt + 1, m.recheck()), 0, "retry");
        meters.counter("safety.scan.retry", "reason", shortReason(reason)).increment();
        return true;
    }

    private void send(String key, SafetyScanMessage m, int priority, String kind) {
        Runnable r = () -> {
            try {
                MessageProperties mp = new MessageProperties();
                mp.setContentType(MessageProperties.CONTENT_TYPE_JSON);
                mp.setPriority(priority);
                mp.setDeliveryMode(org.springframework.amqp.core.MessageDeliveryMode.PERSISTENT);
                Message msg = MessageBuilder.withBody(mapper.writeValueAsBytes(m)).andProperties(mp).build();
                rabbit.send(RabbitMQConstants.IRC_EXCHANGE, key, msg);
                meters.counter("safety.scan.published", "kind", kind).increment();
            } catch (Exception e) {
                meters.counter("safety.scan.publish_failed", "kind", kind).increment();
                log.warn("[SAFETY] could not publish {} for {} — the sweeper will retry: {}", kind, m.assetId(), e.getMessage());
            }
        };
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override public void afterCommit() { r.run(); }
            });
        } else {
            r.run();
        }
    }

    private static String shortReason(String r) {
        if (r == null) return "unknown";
        return r.length() > 30 ? r.substring(0, 30) : r;
    }
}
