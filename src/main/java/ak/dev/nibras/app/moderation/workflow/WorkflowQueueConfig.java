package ak.dev.nibras.app.moderation.workflow;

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

import java.util.List;

/**
 * Broker topology of the quarantine workflow, on the platform's topic exchange:
 *
 * <pre>
 * moderation.workflow.scan  → irc.queue.moderation.workflow.scan   scan jobs (published by the outbox relay)
 * moderation.workflow.dead  → irc.queue.moderation.workflow.dlq    messages the consumer could not even parse
 * </pre>
 *
 * There are deliberately NO TTL retry queues: a failed scan is retried by writing a new outbox row with a future
 * {@code available_at} (exact back-off, jitter, survives a broker restart). Declared unconditionally — cheap and durable —
 * so flipping the mode never needs a topology change.
 */
@Configuration
public class WorkflowQueueConfig {

    public static final String SCAN_KEY = "moderation.workflow.scan";
    public static final String DEAD_KEY = "moderation.workflow.dead";
    public static final String SCAN_QUEUE = "irc.queue.moderation.workflow.scan";
    public static final String DLQ = "irc.queue.moderation.workflow.dlq";

    @Bean
    public Declarables moderationWorkflowQueues(TopicExchange ircExchange) {
        Queue scan = QueueBuilder.durable(SCAN_QUEUE).build();
        Queue dlq = QueueBuilder.durable(DLQ).build();
        Binding b1 = BindingBuilder.bind(scan).to(ircExchange).with(SCAN_KEY);
        Binding b2 = BindingBuilder.bind(dlq).to(ircExchange).with(DEAD_KEY);
        return new Declarables(List.of(scan, dlq, b1, b2));
    }

    /** Few consumers, prefetch 1: the scorers are the bottleneck; backpressure beats an unbounded in-memory queue. */
    @Bean
    public SimpleRabbitListenerContainerFactory workflowListenerContainerFactory(ConnectionFactory cf, WorkflowProperties props) {
        SimpleRabbitListenerContainerFactory f = new SimpleRabbitListenerContainerFactory();
        f.setConnectionFactory(cf);
        int n = Math.max(1, props.getConsumers());
        f.setConcurrentConsumers(n);
        f.setMaxConcurrentConsumers(n);
        f.setPrefetchCount(1);
        f.setDefaultRequeueRejected(false);
        return f;
    }
}
