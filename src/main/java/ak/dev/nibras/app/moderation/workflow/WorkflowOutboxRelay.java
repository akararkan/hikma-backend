package ak.dev.nibras.app.moderation.workflow;

import ak.dev.nibras.app.rabbitmq.constants.RabbitMQConstants;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageBuilder;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

/**
 * The outbox relay (spec step 02: "write outbox event; idempotent worker delivery").
 *
 * <p>Rows were written in the same transaction as the PENDING_SCAN transition, so the broker can be down, the app can
 * crash between commit and publish — the row is still there. The relay takes due rows with {@code FOR UPDATE SKIP LOCKED}
 * (two instances never take the same row), publishes, and stamps {@code sent_at}. A crash between "published" and
 * "stamped" re-publishes the row: harmless, because the consumer's job claim makes delivery idempotent. A publish error
 * leaves the row for the next tick with a short back-off.</p>
 */
@Slf4j
@Component
public class WorkflowOutboxRelay {

    private final WorkflowStore store;
    private final WorkflowProperties props;
    private final RabbitTemplate rabbit;
    private final TransactionTemplate tx;
    private final MeterRegistry meters;
    private final AtomicLong backlog = new AtomicLong();
    private final AtomicLong oldestDueSeconds = new AtomicLong();

    /** Test seam: replaces the broker. Throws to simulate an outage. */
    interface Sender { void send(String routingKey, byte[] body) throws Exception; }
    private volatile Sender sender;

    public WorkflowOutboxRelay(WorkflowStore store, WorkflowProperties props, RabbitTemplate rabbit,
                               PlatformTransactionManager tm, MeterRegistry meters) {
        this.store = store; this.props = props; this.rabbit = rabbit; this.tx = new TransactionTemplate(tm); this.meters = meters;
        meters.gauge("moderation.workflow.outbox.backlog", backlog);
        meters.gauge("moderation.workflow.outbox.oldest_due_seconds", oldestDueSeconds);
    }

    void useSender(Sender s) { this.sender = s; }

    @Scheduled(initialDelayString = "${nibras.moderation.workflow.outbox.initial-delay-ms:10000}",
               fixedDelayString = "${nibras.moderation.workflow.outbox.interval-ms:2000}")
    public void tick() {
        if (!props.getMode().active()) return;
        try {
            relayOnce();
            backlog.set(store.outboxBacklog());
            oldestDueSeconds.set(store.oldestDueOutboxSeconds());
        } catch (Exception e) {
            log.warn("[MOD-WF] outbox relay tick failed: {}", e.getMessage());
        }
    }

    /** @return rows published in this batch */
    public int relayOnce() {
        Integer n = tx.execute(status -> {
            List<WorkflowStore.OutboxRow> due = store.lockDue(Math.max(1, props.getOutbox().getBatchSize()));
            int sent = 0;
            for (WorkflowStore.OutboxRow row : due) {
                try {
                    publish(row);
                    store.markSent(row.id());
                    sent++;
                    meters.counter("moderation.workflow.outbox.published", "event", row.eventType()).increment();
                } catch (Exception e) {
                    int delaySec = (int) Math.min(300, 5L << Math.min(6, row.attempts()));
                    store.markOutboxFailed(row.id(), e.getClass().getSimpleName() + ": " + e.getMessage(), OffsetDateTime.now().plusSeconds(delaySec));
                    meters.counter("moderation.workflow.outbox.failed", "event", row.eventType()).increment();
                    log.warn("[MOD-WF] outbox row {} not published (retry in {}s): {}", row.id(), delaySec, e.getMessage());
                }
            }
            return sent;
        });
        return n == null ? 0 : n;
    }

    private void publish(WorkflowStore.OutboxRow row) throws Exception {
        byte[] body = row.payload().getBytes(StandardCharsets.UTF_8);
        if (sender != null) { sender.send(WorkflowQueueConfig.SCAN_KEY, body); return; }
        MessageProperties mp = new MessageProperties();
        mp.setContentType(MessageProperties.CONTENT_TYPE_JSON);
        mp.setDeliveryMode(org.springframework.amqp.core.MessageDeliveryMode.PERSISTENT);
        mp.setMessageId("wf-outbox-" + row.id());
        Message msg = MessageBuilder.withBody(body).andProperties(mp).build();
        rabbit.send(RabbitMQConstants.IRC_EXCHANGE, WorkflowQueueConfig.SCAN_KEY, msg);
    }
}
