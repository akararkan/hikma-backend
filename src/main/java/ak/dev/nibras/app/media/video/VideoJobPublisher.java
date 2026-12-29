package ak.dev.nibras.app.media.video;

import ak.dev.nibras.app.media.video.VideoModel.Lane;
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
 * Publishes video jobs. Plain JSON (no Spring type header). Like every media publisher it never throws and waits for the
 * surrounding transaction to commit: a failed publish leaves the row UPLOADED / PROCESSING and {@link VideoSweeper}
 * re-enqueues it — the queue is the fast path, the database is the truth.
 */
@Slf4j
@Component
public class VideoJobPublisher {

    private final RabbitTemplate rabbit;
    private final ObjectMapper mapper;
    private final MeterRegistry meters;

    public VideoJobPublisher(RabbitTemplate rabbit, ObjectMapper mapper, MeterRegistry meters) {
        this.rabbit = rabbit; this.mapper = mapper; this.meters = meters;
    }

    public void publish(VideoRow row, Lane lane, int attempt) {
        send(new VideoJob(row.id(), lane.name(), row.processingVersion(), row.configHash(), attempt), VideoQueueConfig.laneKey(lane.name()), lane == Lane.FAST ? 5 : 0);
    }

    /** To a retry queue (TTL backoff) or the dead-letter queue — a routing key either way. */
    public boolean sendRaw(String routingKey, byte[] body) {
        try {
            rabbit.send(RabbitMQConstants.IRC_EXCHANGE, routingKey, MessageBuilder.withBody(body).andProperties(json()).build());
            return true;
        } catch (Exception e) {
            log.warn("[VIDEO] could not publish to {}: {}", routingKey, e.getMessage());
            return false;
        }
    }

    public void send(VideoJob job, String routingKey, int priority) {
        Runnable send = () -> {
            try {
                MessageProperties mp = json();
                mp.setPriority(priority);
                Message m = MessageBuilder.withBody(mapper.writeValueAsBytes(job)).andProperties(mp).build();
                rabbit.send(RabbitMQConstants.IRC_EXCHANGE, routingKey, m);
                meters.counter("video.jobs.published", "lane", job.lane()).increment();
            } catch (Exception e) {
                meters.counter("video.jobs.publish_failed", "lane", job.lane()).increment();
                log.warn("[VIDEO] could not enqueue {} job for {} — the sweeper will retry: {}", job.lane(), job.videoId(), e.getMessage());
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

    static MessageProperties json() {
        MessageProperties mp = new MessageProperties();
        mp.setContentType("application/json");
        mp.setContentEncoding(StandardCharsets.UTF_8.name());
        mp.setDeliveryMode(MessageDeliveryMode.PERSISTENT);
        return mp;
    }
}
