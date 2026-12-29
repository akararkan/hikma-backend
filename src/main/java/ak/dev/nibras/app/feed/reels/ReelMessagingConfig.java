package ak.dev.nibras.app.feed.reels;

import org.springframework.amqp.core.*;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.HashMap;
import java.util.Map;

import static ak.dev.nibras.app.rabbitmq.constants.RabbitMQConstants.IRC_DLX_EXCHANGE;

/**
 * Topology of the Reels watch-event queue (spec §22.4 {@code reels.view.events}): a durable queue bound to the
 * platform's topic exchange with routing key {@code reels.view.#}, dead-lettering exactly like the other pipelines.
 * Kept in this package so the shared RabbitMQ configuration stays untouched.
 */
@Configuration
public class ReelMessagingConfig {

    public static final String QUEUE = "feed.reels.view.events";
    public static final String BINDING_KEY = "reels.view.#";

    @Bean
    public Queue reelViewEventsQueue() {
        Map<String, Object> args = new HashMap<>();
        args.put("x-dead-letter-exchange", IRC_DLX_EXCHANGE);
        args.put("x-dead-letter-routing-key", "dead-letter");
        args.put("x-message-ttl", 86_400_000);            // 24 h: stale watch events are worthless
        return QueueBuilder.durable(QUEUE).withArguments(args).build();
    }

    @Bean
    public Binding reelViewEventsBinding(Queue reelViewEventsQueue, TopicExchange ircExchange) {
        return BindingBuilder.bind(reelViewEventsQueue).to(ircExchange).with(BINDING_KEY);
    }
}
