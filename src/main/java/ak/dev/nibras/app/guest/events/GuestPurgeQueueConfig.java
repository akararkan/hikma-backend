package ak.dev.nibras.app.guest.events;

import ak.dev.nibras.app.guest.config.GuestProperties;
import org.springframework.amqp.core.Binding;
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
 * Queue topology of the guest purge lane, on the platform's topic exchange, with the same retry ladder and DLQ pattern as the search lanes
 * ({@code SearchQueueConfig}): a failed message climbs 5 s, 30 s, 2 min, 10 min, 30 min TTL queues that dead-letter back to the main queue,
 * then lands in {@code irc.queue.guest.purge.dlq}. {@code app.guest.purge.queue-suffix} (tests only) gives a private lane with its own queue names and keys.
 */
@Configuration
public class GuestPurgeQueueConfig {

    public static final String BASE_QUEUE = "irc.queue.guest.purge";
    public static final String BASE_KEY = "guest.purge";
    public static final long[] RETRY_MS = {5_000, 30_000, 120_000, 600_000, 1_800_000};

    @Bean
    public String guestPurgeQueueName(GuestProperties p) { return BASE_QUEUE + p.purgeQueueSuffix(); }

    @Bean
    public String guestPurgeKey(GuestProperties p) { return BASE_KEY + p.purgeQueueSuffix(); }

    @Bean
    public Declarables guestPurgeQueues(TopicExchange ircExchange, GuestProperties p) {
        String queue = BASE_QUEUE + p.purgeQueueSuffix(), key = BASE_KEY + p.purgeQueueSuffix();
        List<Declarable> out = new ArrayList<>();
        Queue dlq = QueueBuilder.durable(queue + ".dlq").build();
        out.add(dlq);
        out.add(BindingBuilder.bind(dlq).to(ircExchange).with(key + ".dead"));
        Queue main = QueueBuilder.durable(queue).build();
        out.add(main);
        Binding b = BindingBuilder.bind(main).to(ircExchange).with(key);
        out.add(b);
        for (int n = 1; n <= RETRY_MS.length; n++) {
            Queue retry = QueueBuilder.durable(queue + ".retry." + n)
                    .withArgument("x-message-ttl", RETRY_MS[n - 1])
                    .withArgument("x-dead-letter-exchange", ircExchange.getName())
                    .withArgument("x-dead-letter-routing-key", key)
                    .build();
            out.add(retry);
            out.add(BindingBuilder.bind(retry).to(ircExchange).with(key + ".retry." + n));
        }
        return new Declarables(out);
    }

    public static String retryKey(String key, int attempt) { return key + ".retry." + Math.min(attempt, RETRY_MS.length); }
}
