package ak.dev.nibras.app.media.image;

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
 * RabbitMQ topology of the image pipeline (spec §9.4), on the platform's existing topic exchange:
 *
 * <pre>
 * image.process.fast      → irc.queue.image.fast        (high priority: thumb, medium, large)
 * image.process.enhance   → irc.queue.image.enhance     (low priority: AVIF, small, full, share, @2x)
 * image.retry.{lane}.{n}  → irc.queue.image.retry.{lane}.{n}   TTL = backoff n, dead-letters back to the lane key
 * image.dead              → irc.queue.image.dlq         (retries exhausted — alerts + replay tool)
 * image.result.#          → irc.queue.image.result      (worker → API: variants, rejections, failures)
 * </pre>
 *
 * The worker acknowledges only after it has published its result; a crash redelivers the message and
 * the {@code media_image_jobs} claim keeps the second delivery from doing the work twice.
 */
@Configuration
public class ImageQueueConfig {

    public static final String FAST_KEY = "image.process.fast";
    public static final String ENHANCE_KEY = "image.process.enhance";
    public static final String DEAD_KEY = "image.dead";
    public static final String RESULT_KEY_PREFIX = "image.result.";
    public static final String FAST_QUEUE = "irc.queue.image.fast";
    public static final String ENHANCE_QUEUE = "irc.queue.image.enhance";
    public static final String DLQ = "irc.queue.image.dlq";
    public static final String RESULT_QUEUE = "irc.queue.image.result";

    /** Retry delays in milliseconds; index = attempt - 1. Keep in step with {@code retry.backoff-seconds}. */
    static final int[] RETRY_TTL_SECONDS = {5, 30, 120, 600, 1800};

    @Bean
    public Declarables imageQueues(TopicExchange ircExchange, ImageOptimizationProperties props) {
        List<Object> out = new ArrayList<>();
        Queue fast = QueueBuilder.durable(FAST_QUEUE).withArgument("x-max-priority", 9).build();
        Queue enhance = QueueBuilder.durable(ENHANCE_QUEUE).build();
        Queue dlq = QueueBuilder.durable(DLQ).build();
        Queue result = QueueBuilder.durable(RESULT_QUEUE).build();
        out.add(fast); out.add(enhance); out.add(dlq); out.add(result);
        out.add(BindingBuilder.bind(fast).to(ircExchange).with(FAST_KEY));
        out.add(BindingBuilder.bind(enhance).to(ircExchange).with(ENHANCE_KEY));
        out.add(BindingBuilder.bind(dlq).to(ircExchange).with(DEAD_KEY));
        out.add(BindingBuilder.bind(result).to(ircExchange).with(RESULT_KEY_PREFIX + "#"));
        for (String lane : List.of("fast", "enhance")) {
            String laneKey = lane.equals("fast") ? FAST_KEY : ENHANCE_KEY;
            for (int n = 1; n <= RETRY_TTL_SECONDS.length; n++) {
                Queue retry = QueueBuilder.durable("irc.queue.image.retry." + lane + "." + n)
                        .withArgument("x-message-ttl", RETRY_TTL_SECONDS[n - 1] * 1000)
                        .withArgument("x-dead-letter-exchange", ircExchange.getName())
                        .withArgument("x-dead-letter-routing-key", laneKey)
                        .build();
                out.add(retry);
                Binding b = BindingBuilder.bind(retry).to(ircExchange).with("image.retry." + lane + "." + n);
                out.add(b);
            }
        }
        return new Declarables(out.toArray(new org.springframework.amqp.core.Declarable[0]));
    }
}
