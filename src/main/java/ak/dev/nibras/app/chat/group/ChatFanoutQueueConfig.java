package ak.dev.nibras.app.chat.group;

import org.springframework.amqp.core.BindingBuilder;
import org.springframework.amqp.core.Declarables;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.core.QueueBuilder;
import org.springframework.amqp.core.TopicExchange;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.List;

/** The queue group-message bells travel on (spec §7.8). Same exchange and dead-letter conventions as the other lanes. */
@Configuration
public class ChatFanoutQueueConfig {

    public static final String DLQ = "irc.queue.chat.fanout.dlq";
    public static final String DEAD_KEY = "chat.fanout.dead";

    @Bean
    public Declarables chatFanoutQueues(TopicExchange ircExchange) {
        Queue main = QueueBuilder.durable(GroupFanoutService.QUEUE)
                .withArgument("x-dead-letter-exchange", ircExchange.getName())
                .withArgument("x-dead-letter-routing-key", DEAD_KEY).build();
        Queue dlq = QueueBuilder.durable(DLQ).build();
        return new Declarables(List.of(main, dlq,
                BindingBuilder.bind(main).to(ircExchange).with(GroupFanoutService.BELL_KEY),
                BindingBuilder.bind(dlq).to(ircExchange).with(DEAD_KEY)));
    }
}
