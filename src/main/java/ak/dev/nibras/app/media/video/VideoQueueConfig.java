package ak.dev.nibras.app.media.video;

import org.springframework.amqp.core.Binding;
import org.springframework.amqp.core.BindingBuilder;
import org.springframework.amqp.core.Declarables;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.core.QueueBuilder;
import org.springframework.amqp.core.TopicExchange;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.ArrayList;
import java.util.List;

/**
 * RabbitMQ topology of the video pipeline (spec §10.3 / §10.4), on the platform's topic exchange — the same conventions as
 * the image pipeline:
 *
 * <pre>
 * video.process.fast        → irc.queue.video.fast        (high priority: first playable rung + poster)
 * video.process.enhance     → irc.queue.video.enhance     (top rung at the slow preset, ladder, packaging)
 * video.process.promotion   → irc.queue.video.promotion   (lowest priority: AV1 for popular videos)
 * video.retry.{lane}.{n}    → irc.queue.video.retry.{lane}.{n}   TTL = backoff n, dead-letters back to the lane key
 * video.dead                → irc.queue.video.dlq         (retries exhausted: alert + replay)
 * </pre>
 *
 * Declared by every instance (declaring is idempotent); only an instance with {@code nibras.video.worker.enabled=true}
 * consumes — so an API-only deployment never runs FFmpeg.
 */
@Configuration
public class VideoQueueConfig {

    public static final String FAST_KEY = "video.process.fast";
    public static final String ENHANCE_KEY = "video.process.enhance";
    public static final String PROMOTION_KEY = "video.process.promotion";
    public static final String DEAD_KEY = "video.dead";
    public static final String FAST_QUEUE = "irc.queue.video.fast";
    public static final String ENHANCE_QUEUE = "irc.queue.video.enhance";
    public static final String PROMOTION_QUEUE = "irc.queue.video.promotion";
    public static final String DLQ = "irc.queue.video.dlq";

    /** Backoff before attempt n+1, seconds. */
    public static final int[] RETRY_TTL_SECONDS = {10, 60, 300, 900, 3600};

    public static String retryKey(String lane, int n) { return "video.retry." + lane.toLowerCase() + "." + n; }

    public static String laneKey(String lane) {
        return switch (lane) {
            case "FAST" -> FAST_KEY;
            case "PROMOTION" -> PROMOTION_KEY;
            default -> ENHANCE_KEY;
        };
    }

    @Bean
    public Declarables videoQueues(TopicExchange ircExchange) {
        List<Object> out = new ArrayList<>();
        Queue fast = QueueBuilder.durable(FAST_QUEUE).withArgument("x-max-priority", 9).build();
        Queue enhance = QueueBuilder.durable(ENHANCE_QUEUE).build();
        Queue promotion = QueueBuilder.durable(PROMOTION_QUEUE).build();
        Queue dlq = QueueBuilder.durable(DLQ).build();
        out.add(fast); out.add(enhance); out.add(promotion); out.add(dlq);
        out.add(BindingBuilder.bind(fast).to(ircExchange).with(FAST_KEY));
        out.add(BindingBuilder.bind(enhance).to(ircExchange).with(ENHANCE_KEY));
        out.add(BindingBuilder.bind(promotion).to(ircExchange).with(PROMOTION_KEY));
        out.add(BindingBuilder.bind(dlq).to(ircExchange).with(DEAD_KEY));
        for (String lane : List.of("fast", "enhance", "promotion")) {
            String key = laneKey(lane.toUpperCase());
            for (int n = 1; n <= RETRY_TTL_SECONDS.length; n++) {
                Queue retry = QueueBuilder.durable("irc.queue.video.retry." + lane + "." + n)
                        .withArgument("x-message-ttl", RETRY_TTL_SECONDS[n - 1] * 1000)
                        .withArgument("x-dead-letter-exchange", ircExchange.getName())
                        .withArgument("x-dead-letter-routing-key", key)
                        .build();
                out.add(retry);
                Binding b = BindingBuilder.bind(retry).to(ircExchange).with(retryKey(lane, n));
                out.add(b);
            }
        }
        return new Declarables(out.toArray(new org.springframework.amqp.core.Declarable[0]));
    }
}
