package ak.dev.nibras.app.moderation.text.job;

import org.springframework.amqp.core.Binding;
import org.springframework.amqp.core.BindingBuilder;
import org.springframework.amqp.core.Declarables;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.core.QueueBuilder;
import org.springframework.amqp.core.TopicExchange;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import static ak.dev.nibras.app.rabbitmq.constants.RabbitMQConstants.IRC_DLX_EXCHANGE;

/**
 * The rescan lane of text moderation v2: queue {@code irc.queue.modtext.rescan}, routing key {@code modtext.rescan}. The key deliberately does NOT
 * start with {@code moderation.}: the older lane binds {@code moderation.#} and its worker would take these messages. Same arguments as the
 * platform's other queues (a dead-letter exchange and 24 hours of life). A lost message costs nothing but time: the nightly sweep sends it again.
 */
@Configuration
public class TextRescanQueueConfig {

    public static final String KEY = "modtext.rescan";
    public static final String QUEUE = "irc.queue.modtext.rescan";

    @Bean
    public Declarables modtextRescanQueue(TopicExchange ircExchange) {
        Queue q = QueueBuilder.durable(QUEUE)
                .withArgument("x-dead-letter-exchange", IRC_DLX_EXCHANGE)
                .withArgument("x-dead-letter-routing-key", "dead-letter")
                .withArgument("x-message-ttl", 86_400_000)
                .build();
        Binding b = BindingBuilder.bind(q).to(ircExchange).with(KEY);
        return new Declarables(q, b);
    }
}
