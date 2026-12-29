package ak.dev.nibras.app.media.image;

import ak.dev.nibras.app.media.image.ImageModel.JobMessage;
import ak.dev.nibras.app.media.image.ImageModel.Lane;
import ak.dev.nibras.app.media.image.ImageStore.ImageRow;
import ak.dev.nibras.app.rabbitmq.constants.RabbitMQConstants;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageBuilder;
import org.springframework.amqp.core.MessageDeliveryMode;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.nio.charset.StandardCharsets;

/**
 * Publishes image jobs. The body is plain JSON with no Spring type header, because the consumer is a Node
 * worker. Like every other media publisher it never throws and waits for the surrounding transaction to
 * commit: a failed publish leaves the row UPLOADED/PROCESSING and {@link ImageSweeper} re-enqueues it — the
 * queue is the fast path, the database is the truth.
 */
@Slf4j
@Component
public class ImageJobPublisher {

    private final RabbitTemplate rabbit;
    private final ObjectMapper mapper;
    private final ImageOptimizationProperties props;
    private final MeterRegistry meters;

    public ImageJobPublisher(RabbitTemplate rabbit, ObjectMapper mapper, ImageOptimizationProperties props, MeterRegistry meters) {
        this.rabbit = rabbit; this.mapper = mapper; this.props = props; this.meters = meters;
    }

    public void publish(ImageRow row, Lane lane, int attempt) {
        JobMessage job = new JobMessage(row.id(), row.ownerId(), lane.name(), row.originalKey(), row.originalSha256(),
                row.processingVersion(), row.configHash(), row.surface(), row.tierCap(), row.source(), attempt, props.workerConfig(),
                ImageKeys.variantPrefixFor(row.surface()));
        Runnable send = () -> {
            try {
                byte[] body = mapper.writeValueAsBytes(job);
                MessageProperties mp = MessagePropertiesFactory.json();
                mp.setPriority(lane == Lane.FAST ? 5 : 0);
                Message m = MessageBuilder.withBody(body).andProperties(mp).build();
                rabbit.send(RabbitMQConstants.IRC_EXCHANGE, lane == Lane.FAST ? ImageQueueConfig.FAST_KEY : ImageQueueConfig.ENHANCE_KEY, m);
                meters.counter("images.jobs.published", "lane", lane.name()).increment();
                log.debug("[IMAGE] published {} job for {} (v{}, attempt {}, {} bytes)", lane, row.id(), row.processingVersion(), attempt, body.length);
            } catch (Exception e) {
                meters.counter("images.jobs.publish_failed", "lane", lane.name()).increment();
                log.warn("[IMAGE] could not enqueue {} job for {} — the sweeper will retry: {}", lane, row.id(), e.getMessage());
            }
        };
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override public void afterCommit() { send.run(); }
            });
        } else {
            send.run();
        }
    }

    /** Re-publish a message the worker parked in the dead-letter queue (the replay tool). */
    public boolean replayRaw(byte[] body, Lane lane) {
        try {
            rabbit.send(RabbitMQConstants.IRC_EXCHANGE, lane == Lane.FAST ? ImageQueueConfig.FAST_KEY : ImageQueueConfig.ENHANCE_KEY,
                    MessageBuilder.withBody(body).andProperties(MessagePropertiesFactory.json()).build());
            return true;
        } catch (Exception e) {
            log.warn("[IMAGE] replay failed: {}", e.getMessage());
            return false;
        }
    }

    /** JSON, persistent, UTF-8 — no {@code __TypeId__}. */
    static final class MessagePropertiesFactory {
        static MessageProperties json() {
            MessageProperties mp = new MessageProperties();
            mp.setContentType("application/json");
            mp.setContentEncoding(StandardCharsets.UTF_8.name());
            mp.setDeliveryMode(MessageDeliveryMode.PERSISTENT);
            return mp;
        }
    }
}
