package ak.dev.nibras.app.search.index;

import ak.dev.nibras.app.search.SearchProperties;
import ak.dev.nibras.app.search.enrich.EnrichmentPipeline;
import ak.dev.nibras.app.search.enrich.EnrichmentStore;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.core.*;

import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.springframework.amqp.core.Queue;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Idempotent consumers, the retry ladder and the DLQ (spec §12), and the declared topology. */
class IndexConsumerAndQueueTest {

    final SearchIndexer indexer = mock(SearchIndexer.class);
    final SearchSync sync = mock(SearchSync.class);
    final SearchProperties props = new SearchProperties();
    final SearchIndexConsumer consumer = new SearchIndexConsumer(indexer, sync, props, new ObjectMapper(), new SimpleMeterRegistry(), mock(EnrichmentPipeline.class), mock(EnrichmentStore.class));

    static Message msg(String json) { return new Message(json.getBytes(StandardCharsets.UTF_8), new MessageProperties()); }
    static String body(UUID id, int attempt) { return "{\"type\":\"POST\",\"id\":\"" + id + "\",\"attempt\":" + attempt + "}"; }

    @Test void aMessageIndexesThePostAndDuplicatesAreHarmless() {
        UUID id = UUID.randomUUID();
        when(indexer.indexPost(id, false)).thenReturn(SearchIndexer.Outcome.REMOVED);
        consumer.onUpsert(msg(body(id, 0)));
        consumer.onUpsert(msg(body(id, 0)));
        verify(indexer, times(2)).indexPost(id, false);          // idempotent: the indexer re-reads the source of truth each time
        verifyNoInteractions(sync);
    }

    @Test void aTransientFailureClimbsTheRetryLadder() {
        UUID id = UUID.randomUUID();
        when(indexer.indexPost(any(), anyBoolean())).thenThrow(new IllegalStateException("db blip"));
        consumer.onUpsert(msg(body(id, 0)));
        verify(sync).publish(eq("search.index.upsert.retry.1"), eq(id), eq("RETRY"), eq(1));
        consumer.onUpsert(msg(body(id, 2)));
        verify(sync).publish(eq("search.index.upsert.retry.3"), eq(id), eq("RETRY"), eq(3));
    }

    @Test void afterTheLastRungThePostGoesToTheDeadLetterQueue() {
        UUID id = UUID.randomUUID();
        when(indexer.indexPost(any(), anyBoolean())).thenThrow(new IllegalStateException("still failing"));
        consumer.onUpsert(msg(body(id, props.getIndex().getMaxRetries())));
        verify(sync).publish(eq(SearchQueueConfig.KEY_DEAD), eq(id), startsWith("DEAD:"), anyInt());
    }

    @Test void anUnreadableMessageIsDroppedNotRetriedForever() {
        consumer.onUpsert(msg("not json"));
        consumer.onUpsert(msg("{\"id\":\"not-a-uuid\"}"));
        verifyNoInteractions(indexer, sync);
    }

    @Test void theTopologyDeclaresEveryLaneWithRetryQueuesAndOneDlq() {
        TopicExchange ex = new TopicExchange("irc.topic.exchange");
        Declarables d = new SearchQueueConfig().searchQueues(ex);
        Set<String> queues = new HashSet<>();
        for (Declarable x : d.getDeclarables()) if (x instanceof Queue q) queues.add(q.getName());
        for (String lane : List.of(SearchQueueConfig.INDEX_UPSERT, SearchQueueConfig.INDEX_DELETE, SearchQueueConfig.ENRICH_LANGUAGE, SearchQueueConfig.ENRICH_OCR,
                SearchQueueConfig.ENRICH_ASR, SearchQueueConfig.ENRICH_EMBED, SearchQueueConfig.TAGS_STATS, SearchQueueConfig.FEEDBACK_INGEST, SearchQueueConfig.REINDEX)) {
            assertTrue(queues.contains(lane), lane);
            for (int n = 1; n <= SearchQueueConfig.RETRY_MS.length; n++) assertTrue(queues.contains(lane + ".retry." + n), lane + " retry " + n);
        }
        assertTrue(queues.contains(SearchQueueConfig.DLQ));
        // retry queues dead-letter back to their own lane's routing key
        Queue retry = d.getDeclarables().stream().filter(x -> x instanceof Queue q && q.getName().equals("irc.queue.search.index.upsert.retry.2")).map(x -> (Queue) x).findFirst().orElseThrow();
        assertEquals("search.index.upsert", retry.getArguments().get("x-dead-letter-routing-key"));
        assertEquals(30_000L, retry.getArguments().get("x-message-ttl"));
    }

    @Test void syncFallsBackToDirectIndexingWhenTheBrokerIsDown() throws Exception {
        org.springframework.amqp.rabbit.core.RabbitTemplate rabbit = mock(org.springframework.amqp.rabbit.core.RabbitTemplate.class);
        doThrow(new org.springframework.amqp.AmqpConnectException(new RuntimeException("no broker"))).when(rabbit).send(anyString(), anyString(), any(Message.class));
        SearchSync s = spy(new SearchSync(rabbit, new ObjectMapper(), props, indexer, new SimpleMeterRegistry()));
        doNothing().when(s).direct(any());
        UUID id = UUID.randomUUID();
        s.contentChanged(id, "UPSERT");
        verify(s).direct(id);
        props.setEnabled(false);
        clearInvocations(rabbit);
        s.contentChanged(id, "UPSERT");
        verifyNoInteractions(rabbit);   // switched off: no hooks fire
        props.setEnabled(true);
    }
}
