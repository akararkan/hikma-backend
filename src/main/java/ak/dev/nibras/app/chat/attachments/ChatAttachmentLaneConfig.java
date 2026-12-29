package ak.dev.nibras.app.chat.attachments;

import ak.dev.nibras.app.chat.extras.ChatExtrasProperties;
import org.springframework.amqp.core.BindingBuilder;
import org.springframework.amqp.core.Declarable;
import org.springframework.amqp.core.Declarables;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.core.QueueBuilder;
import org.springframework.amqp.core.TopicExchange;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.ArrayList;
import java.util.List;

import static ak.dev.nibras.app.chat.attachments.ChatAttachmentLane.*;

/** BF1: queue topology of the chat attachment worker lane (see {@link ChatAttachmentLane}). Same exchange and DLQ conventions as the other lanes. */
@Configuration
public class ChatAttachmentLaneConfig {

    @Bean
    public Declarables chatAttachmentQueues(TopicExchange ircExchange, ChatExtrasProperties props) {
        List<Declarable> d = new ArrayList<>();
        Queue main = QueueBuilder.durable(QUEUE)
                .withArgument("x-dead-letter-exchange", ircExchange.getName())
                .withArgument("x-dead-letter-routing-key", DEAD_KEY).build();
        Queue dlq = QueueBuilder.durable(DLQ).build();
        d.add(main);
        d.add(dlq);
        d.add(BindingBuilder.bind(main).to(ircExchange).with(PROCESS_KEY));
        d.add(BindingBuilder.bind(dlq).to(ircExchange).with(DEAD_KEY));
        List<Integer> delays = props.getWorkerLane().getRetryDelaysSeconds();
        for (int i = 0; i < delays.size(); i++) {
            Queue retry = QueueBuilder.durable(RETRY_QUEUE_PREFIX + i)
                    .withArgument("x-message-ttl", delays.get(i) * 1000)
                    .withArgument("x-dead-letter-exchange", ircExchange.getName())
                    .withArgument("x-dead-letter-routing-key", PROCESS_KEY).build();
            d.add(retry);
            d.add(BindingBuilder.bind(retry).to(ircExchange).with(RETRY_KEY_PREFIX + i));
        }
        return new Declarables(d);
    }

}
