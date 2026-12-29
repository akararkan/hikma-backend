package ak.dev.nibras.app.settings.data.erasure;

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

/**
 * The account-erasure lane on the platform exchange: one work queue, a TTL retry ladder that dead-letters back to the work
 * key, and a DLQ (alert on its depth). Low volume, so one consumer is plenty.
 */
@Configuration
public class AccountErasureQueueConfig {

    public static final String RUN_KEY = "account.erasure.run";
    public static final String DEAD_KEY = "account.erasure.dead";
    public static final String QUEUE = "irc.queue.account.erasure";
    public static final String DLQ = "irc.queue.account.erasure.dlq";
    public static final String RETRY_KEY_PREFIX = "account.erasure.retry.";

    /** Delay before retry n (1-based). */
    static final int[] RETRY_TTL_SECONDS = {30, 120, 600, 3600};

    @Bean
    public Declarables accountErasureQueues(TopicExchange ircExchange) {
        List<Declarable> out = new ArrayList<>();
        Queue work = QueueBuilder.durable(QUEUE).build();
        Queue dlq = QueueBuilder.durable(DLQ).build();
        out.add(work); out.add(dlq);
        out.add(BindingBuilder.bind(work).to(ircExchange).with(RUN_KEY));
        out.add(BindingBuilder.bind(dlq).to(ircExchange).with(DEAD_KEY));
        for (int n = 1; n <= RETRY_TTL_SECONDS.length; n++) {
            Queue retry = QueueBuilder.durable("irc.queue.account.erasure.retry." + n)
                    .withArgument("x-message-ttl", RETRY_TTL_SECONDS[n - 1] * 1000)
                    .withArgument("x-dead-letter-exchange", ircExchange.getName())
                    .withArgument("x-dead-letter-routing-key", RUN_KEY)
                    .build();
            out.add(retry);
            out.add(BindingBuilder.bind(retry).to(ircExchange).with(RETRY_KEY_PREFIX + n));
        }
        return new Declarables(out.toArray(new Declarable[0]));
    }
}
