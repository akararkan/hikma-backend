package ak.dev.nibras.app.search.index;

import org.springframework.amqp.core.*;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.ArrayList;
import java.util.List;

/**
 * Queue topology of the search engine (spec §12), declared on the platform's topic exchange. Every lane has a retry ladder
 * (TTL queues that dead-letter back to the main queue) and shares one DLQ. Enrichment lanes are low priority with bounded
 * concurrency so they can never starve uploads, moderation or the feed.
 */
@Configuration
public class SearchQueueConfig {

    public static final String EXCHANGE_KEY_PREFIX = "search.";
    public static final String INDEX_UPSERT = "irc.queue.search.index.upsert";
    public static final String INDEX_DELETE = "irc.queue.search.index.delete";
    public static final String ENRICH_LANGUAGE = "irc.queue.search.enrich.language";
    public static final String ENRICH_OCR = "irc.queue.search.enrich.ocr";
    public static final String ENRICH_ASR = "irc.queue.search.enrich.asr";
    public static final String ENRICH_EMBED = "irc.queue.search.enrich.embed";
    public static final String TAGS_STATS = "irc.queue.search.tags.stats";
    public static final String FEEDBACK_INGEST = "irc.queue.search.feedback.ingest";
    public static final String REINDEX = "irc.queue.search.reindex";
    public static final String DLQ = "irc.queue.search.dlq";

    public static final String KEY_INDEX_UPSERT = "search.index.upsert";
    public static final String KEY_INDEX_DELETE = "search.index.delete";
    public static final String KEY_ENRICH_PREFIX = "search.enrich.";
    public static final String KEY_TAGS_STATS = "search.tags.stats";
    public static final String KEY_FEEDBACK = "search.feedback.ingest";
    public static final String KEY_REINDEX = "search.reindex";
    public static final String KEY_DEAD = "search.dead";

    /** Retry delays in milliseconds: 5 s, 30 s, 2 min, 10 min, 30 min. */
    public static final long[] RETRY_MS = {5_000, 30_000, 120_000, 600_000, 1_800_000};

    @Bean
    public Declarables searchQueues(TopicExchange ircExchange) {
        List<Declarable> out = new ArrayList<>();
        out.add(QueueBuilder.durable(DLQ).build());
        out.add(BindingBuilder.bind(QueueBuilder.durable(DLQ).build()).to(ircExchange).with(KEY_DEAD));
        lane(out, ircExchange, INDEX_UPSERT, KEY_INDEX_UPSERT);
        lane(out, ircExchange, INDEX_DELETE, KEY_INDEX_DELETE);
        lane(out, ircExchange, ENRICH_LANGUAGE, KEY_ENRICH_PREFIX + "language");
        lane(out, ircExchange, ENRICH_OCR, KEY_ENRICH_PREFIX + "ocr");
        lane(out, ircExchange, ENRICH_ASR, KEY_ENRICH_PREFIX + "asr");
        lane(out, ircExchange, ENRICH_EMBED, KEY_ENRICH_PREFIX + "embed");
        lane(out, ircExchange, TAGS_STATS, KEY_TAGS_STATS);
        lane(out, ircExchange, FEEDBACK_INGEST, KEY_FEEDBACK);
        lane(out, ircExchange, REINDEX, KEY_REINDEX);
        return new Declarables(out);
    }

    private static void lane(List<Declarable> out, TopicExchange ex, String queue, String key) {
        Queue main = QueueBuilder.durable(queue).build();
        out.add(main);
        out.add(BindingBuilder.bind(main).to(ex).with(key));
        for (int n = 1; n <= RETRY_MS.length; n++) {
            Queue retry = QueueBuilder.durable(queue + ".retry." + n)
                    .withArgument("x-message-ttl", RETRY_MS[n - 1])
                    .withArgument("x-dead-letter-exchange", ex.getName())
                    .withArgument("x-dead-letter-routing-key", key)
                    .build();
            out.add(retry);
            out.add(BindingBuilder.bind(retry).to(ex).with(key + ".retry." + n));
        }
    }

    public static String retryKey(String key, int attempt) { return key + ".retry." + Math.min(attempt, RETRY_MS.length); }
}
