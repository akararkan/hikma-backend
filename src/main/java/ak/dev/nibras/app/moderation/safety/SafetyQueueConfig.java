package ak.dev.nibras.app.moderation.safety;

import org.springframework.amqp.core.Binding;
import org.springframework.amqp.core.BindingBuilder;
import org.springframework.amqp.core.Declarables;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.core.QueueBuilder;
import org.springframework.amqp.core.TopicExchange;
import org.springframework.amqp.rabbit.config.SimpleRabbitListenerContainerFactory;
import org.springframework.amqp.rabbit.connection.ConnectionFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.ArrayList;
import java.util.List;

/**
 * The ShieldGemma lane (spec §4.1 "a separate low-concurrency queue/lane"), on the platform's topic exchange:
 *
 * <pre>
 * safety.scan          → irc.queue.safety.scan          one consumer, prefetch 1 (the model is the bottleneck)
 * safety.retry.{n}     → irc.queue.safety.retry.{n}     TTL = back-off n, dead-letters back to safety.scan
 * safety.dead          → irc.queue.safety.dlq           retries exhausted — alert + replay
 * </pre>
 *
 * Declared unconditionally (cheap, durable) so toggling the feature never needs a topology change; the listener
 * itself only starts when the layer is enabled ({@link SafetyScanListener}).
 */
@Configuration
public class SafetyQueueConfig {

    public static final String SCAN_KEY = "safety.scan";
    public static final String DEAD_KEY = "safety.dead";
    public static final String RETRY_KEY_PREFIX = "safety.retry.";
    public static final String SCAN_QUEUE = "irc.queue.safety.scan";
    public static final String DLQ = "irc.queue.safety.dlq";
    public static final String RETRY_QUEUE_PREFIX = "irc.queue.safety.retry.";

    @Bean
    public Declarables safetyQueues(TopicExchange ircExchange, ShieldGemmaProperties props) {
        List<Object> out = new ArrayList<>();
        Queue scan = QueueBuilder.durable(SCAN_QUEUE).withArgument("x-max-priority", 9).build();
        Queue dlq = QueueBuilder.durable(DLQ).build();
        out.add(scan); out.add(dlq);
        out.add(BindingBuilder.bind(scan).to(ircExchange).with(SCAN_KEY));
        out.add(BindingBuilder.bind(dlq).to(ircExchange).with(DEAD_KEY));
        int[] backoff = props.getQueue().getBackoffSeconds();
        for (int n = 1; n <= backoff.length; n++) {
            Queue retry = QueueBuilder.durable(RETRY_QUEUE_PREFIX + n)
                    .withArgument("x-message-ttl", backoff[n - 1] * 1000)
                    .withArgument("x-dead-letter-exchange", ircExchange.getName())
                    .withArgument("x-dead-letter-routing-key", SCAN_KEY)
                    .build();
            out.add(retry);
            Binding b = BindingBuilder.bind(retry).to(ircExchange).with(RETRY_KEY_PREFIX + n);
            out.add(b);
        }
        return new Declarables(out.toArray(new org.springframework.amqp.core.Declarable[0]));
    }

    /** One consumer, prefetch 1: backpressure instead of an unbounded in-memory queue (spec §10). */
    @Bean
    public SimpleRabbitListenerContainerFactory safetyListenerContainerFactory(ConnectionFactory cf) {
        SimpleRabbitListenerContainerFactory f = new SimpleRabbitListenerContainerFactory();
        f.setConnectionFactory(cf);
        f.setConcurrentConsumers(1);
        f.setMaxConcurrentConsumers(1);
        f.setPrefetchCount(1);
        f.setDefaultRequeueRejected(false);
        return f;
    }
}
