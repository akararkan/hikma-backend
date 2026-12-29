package ak.dev.nibras.app.chat.attachments;

import ak.dev.nibras.app.chat.extras.ChatExtrasProperties;
import ak.dev.nibras.app.rabbitmq.constants.RabbitMQConstants;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.AmqpRejectAndDontRequeueException;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageBuilder;
import org.springframework.amqp.core.MessageDeliveryMode;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.stereotype.Component;
import org.springframework.context.annotation.Lazy;

import java.nio.charset.StandardCharsets;
import java.util.UUID;

/**
 * BF1: the chat attachment worker lane (spec §2.3 step 4 "worker scans, converts…", same conventions as the image and
 * video lanes). The malware scan and the voice normalisation no longer run on the API's async executor but on a
 * RabbitMQ queue:
 *
 * <pre>
 *  chat.attachment.process ──► irc.queue.chat.attachment ──► worker: claim → process → ack
 *                                     │  (unexpected crash)                │ RETRY
 *                                     ▼                                    ▼
 *                       irc.queue.chat.attachment.dlq      irc.queue.chat.attachment.retry.{n}  (TTL = delay n)
 *                                                                          │ expires
 *                                                                          └──► chat.attachment.process
 * </pre>
 *
 * <ul>
 *   <li>Exactly-once processing comes from the DB claim ({@link ChatAttachmentStore#claim}) — a redelivered or
 *       duplicated message for a row another worker holds is acknowledged and dropped.</li>
 *   <li>The message is acknowledged only after the outcome is written (the store's updates are autocommit).</li>
 *   <li>Retries use the TTL queues with growing delays; the attempt count lives in the row, and after the configured
 *       attempts the processor ends it FAILED — never READY.</li>
 *   <li>Broker unreachable → the job runs in-process ({@code worker-lane.fallback-in-process}); the sweeper re-drives
 *       stuck PROCESSING rows either way.</li>
 * </ul>
 */
@Slf4j
@Component
public class ChatAttachmentLane {

    public static final String QUEUE = "irc.queue.chat.attachment";
    public static final String DLQ = "irc.queue.chat.attachment.dlq";
    public static final String PROCESS_KEY = "chat.attachment.process";
    public static final String DEAD_KEY = "chat.attachment.dead";
    static final String RETRY_QUEUE_PREFIX = "irc.queue.chat.attachment.retry.";
    static final String RETRY_KEY_PREFIX = "chat.attachment.retry.";

    private final ChatExtrasProperties extras;
    private final ChatAttachmentStore store;
    private final ChatAttachmentProcessor processor;
    private final RabbitTemplate rabbit;
    private final MeterRegistry meters;
    private final String workerId = "api-" + UUID.randomUUID().toString().substring(0, 8);

    public ChatAttachmentLane(ChatExtrasProperties extras, ChatAttachmentStore store, @Lazy ChatAttachmentProcessor processor,
                              RabbitTemplate rabbit, MeterRegistry meters) {
        this.extras = extras; this.store = store; this.processor = processor; this.rabbit = rabbit; this.meters = meters;
    }

    // ── publish ──────────────────────────────────────────────────────────────

    /** Queues a PROCESSING row. False when the lane is off or the broker refused. */
    public boolean publish(UUID attachmentId) {
        return send(PROCESS_KEY, attachmentId, "queue");
    }

    /**
     * True when the job is taken care of without the caller: queued, or — broker down with
     * {@code fallback-in-process=false} — left PROCESSING for the sweeper. False: run it in-process now.
     */
    public boolean dispatch(UUID attachmentId) {
        if (!extras.getWorkerLane().isEnabled()) return false;
        if (publish(attachmentId)) return true;
        return !extras.getWorkerLane().isFallbackInProcess();
    }

    /** Queues the next attempt after a transient failure, on the retry queue of that attempt's delay. */
    boolean publishRetry(UUID attachmentId, int attemptsSoFar) {
        int idx = retryIndex(attemptsSoFar, extras.getWorkerLane().getRetryDelaysSeconds().size());
        return send(RETRY_KEY_PREFIX + idx, attachmentId, "retry");
    }

    /** attempts 1 → retry queue 0, 2 → 1, … capped at the last (longest) delay. */
    static int retryIndex(int attemptsSoFar, int queues) {
        return Math.max(0, Math.min(queues - 1, attemptsSoFar - 1));
    }

    private boolean send(String routingKey, UUID id, String path) {
        if (!extras.getWorkerLane().isEnabled()) return false;
        try {
            MessageProperties mp = new MessageProperties();
            mp.setContentType("text/plain");
            mp.setContentEncoding(StandardCharsets.UTF_8.name());
            mp.setDeliveryMode(MessageDeliveryMode.PERSISTENT);
            Message m = MessageBuilder.withBody(id.toString().getBytes(StandardCharsets.UTF_8)).andProperties(mp).build();
            rabbit.send(RabbitMQConstants.IRC_EXCHANGE, routingKey, m);
            meters.counter("chat.attachment.lane", "path", path).increment();
            return true;
        } catch (RuntimeException e) {
            meters.counter("chat.attachment.lane", "path", "unavailable").increment();
            log.warn("[CHAT-ATT] worker lane unavailable ({}): {}", path, e.getMessage());
            return false;
        }
    }

    // ── consume ──────────────────────────────────────────────────────────────

    @RabbitListener(queues = QUEUE, concurrency = "${nibras.chat.extras.worker-lane.concurrency:2}")
    public void onJob(Message message) {
        UUID id;
        try {
            id = UUID.fromString(new String(message.getBody(), StandardCharsets.UTF_8).trim());
        } catch (RuntimeException bad) {
            log.warn("[CHAT-ATT] dropping unreadable lane message");
            return;                                               // would never parse on a retry
        }
        try {
            handle(id);
        } catch (RuntimeException crash) {
            // A crash that is not a classified outcome: dead-letter it with the reason in the log, never loop.
            log.error("[CHAT-ATT] lane job {} crashed: {}", id, crash.toString());
            throw new AmqpRejectAndDontRequeueException("chat attachment " + id + " crashed", crash);
        }
    }

    /** One job: claim, process, release; re-queue on a transient failure. Package-private for tests. */
    ChatAttachmentProcessor.Outcome handle(UUID id) {
        int lease = extras.getWorkerLane().getClaimLeaseSeconds();
        if (!store.claim(id, workerId, lease)) {
            meters.counter("chat.attachment.lane", "path", "skipped").increment();
            return ChatAttachmentProcessor.Outcome.SKIPPED;       // another worker holds it, or it is no longer PROCESSING
        }
        ChatAttachmentProcessor.Outcome o;
        try {
            o = processor.process(id);
        } finally {
            store.releaseClaim(id, workerId);
        }
        if (o == ChatAttachmentProcessor.Outcome.RETRY) {
            int attempts = store.find(id).map(ChatAttachment::attempts).orElse(1);
            if (!publishRetry(id, attempts)) {
                log.debug("[CHAT-ATT] retry of {} left to the sweeper (lane unavailable)", id);
            }
        }
        return o;
    }

    /** Diagnostics for the admin config endpoint. */
    public String workerId() { return workerId; }
}
