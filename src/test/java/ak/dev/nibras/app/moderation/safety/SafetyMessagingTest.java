package ak.dev.nibras.app.moderation.safety;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.core.Declarable;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageBuilder;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.core.TopicExchange;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.mockito.ArgumentCaptor;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** The ShieldGemma lane: topology, retry-then-DLQ policy, and the listener's "never lose, never approve" behaviour. */
class SafetyMessagingTest {

    RabbitTemplate rabbit;
    ShieldGemmaProperties props;
    SafetyScanPublisher publisher;
    final ObjectMapper mapper = new ObjectMapper();
    final UUID id = UUID.randomUUID();

    @BeforeEach
    void setUp() {
        rabbit = mock(RabbitTemplate.class);
        props = new ShieldGemmaProperties();
        publisher = new SafetyScanPublisher(rabbit, mapper, props, new SimpleMeterRegistry());
    }

    private String lastKey() {
        ArgumentCaptor<String> key = ArgumentCaptor.forClass(String.class);
        verify(rabbit, atLeastOnce()).send(eq("irc.topic.exchange"), key.capture(), any(Message.class));
        return key.getAllValues().get(key.getAllValues().size() - 1);
    }

    @Test
    void topologyHasOneScanQueueADlqAndOneRetryQueuePerBackoffStepThatReturnsToTheScanKey() {
        var cfg = new SafetyQueueConfig();
        var decl = cfg.safetyQueues(new TopicExchange("irc.topic.exchange"), props);
        long queues = decl.getDeclarables().stream().filter(d -> d instanceof Queue).count();
        assertEquals(2 + props.getQueue().getBackoffSeconds().length, queues);
        Queue retry1 = decl.getDeclarables().stream().filter(d -> d instanceof Queue q && q.getName().equals("irc.queue.safety.retry.1"))
                .map(d -> (Queue) d).findFirst().orElseThrow();
        assertEquals(10_000, retry1.getArguments().get("x-message-ttl"));
        assertEquals(SafetyQueueConfig.SCAN_KEY, retry1.getArguments().get("x-dead-letter-routing-key"));
        var factory = cfg.safetyListenerContainerFactory(mock(org.springframework.amqp.rabbit.connection.ConnectionFactory.class));
        assertNotNull(factory, "prefetch-1 single-consumer factory exists");
    }

    @Test
    void failuresWalkTheBackoffLadderThenGoToTheDlq() {
        for (int attempt = 1; attempt < props.getQueue().getMaxAttempts(); attempt++) {
            assertTrue(publisher.retryOrDead(new SafetyScanMessage(id, attempt, false), "down"));
            assertEquals("safety.retry." + attempt, lastKey());
        }
        assertFalse(publisher.retryOrDead(new SafetyScanMessage(id, props.getQueue().getMaxAttempts(), false), "down"));
        assertEquals(SafetyQueueConfig.DEAD_KEY, lastKey());
    }

    @Test
    void thePublishedBodyCarriesNoImageBytesOnlyTheAssetId() throws Exception {
        publisher.publishScan(id, true, true);
        ArgumentCaptor<Message> m = ArgumentCaptor.forClass(Message.class);
        verify(rabbit).send(eq("irc.topic.exchange"), eq(SafetyQueueConfig.SCAN_KEY), m.capture());
        SafetyScanMessage back = mapper.readValue(m.getValue().getBody(), SafetyScanMessage.class);
        assertEquals(id, back.assetId());
        assertTrue(back.recheck());
        assertTrue(m.getValue().getBody().length < 200);
        assertEquals(8, m.getValue().getMessageProperties().getPriority());
    }

    @Test
    void aBrokerFailureNeverThrowsIntoTheCaller() {
        doThrow(new RuntimeException("broker down")).when(rabbit).send(anyString(), anyString(), any(Message.class));
        assertDoesNotThrow(() -> publisher.publishScan(id, false, false));
    }

    // ── listener ─────────────────────────────────────────────────────────

    private Message body(Object o) throws Exception { return MessageBuilder.withBody(mapper.writeValueAsBytes(o)).build(); }

    @Test
    void listenerRetriesOnRetryAndOnUnexpectedErrorsAndEscalatesOnlyWhenExhausted() throws Exception {
        SafetyScanService svc = mock(SafetyScanService.class);
        SafetyScanPublisher pub = mock(SafetyScanPublisher.class);
        SafetyScanListener l = new SafetyScanListener(svc, pub, mapper);
        SafetyScanMessage m = new SafetyScanMessage(id, 2, false);

        doThrow(new SafetyRetryException("down", 0, null)).when(svc).scan(any());
        when(pub.retryOrDead(any(), any())).thenReturn(true);
        l.onScan(body(m));
        verify(pub).retryOrDead(any(), any());
        verify(svc, never()).onExhausted(any(), any());

        reset(pub);
        doThrow(new IllegalStateException("boom")).when(svc).scan(any());
        when(pub.retryOrDead(any(), any())).thenReturn(false);
        l.onScan(body(m));
        verify(svc).onExhausted(eq(id), any());
    }

    @Test
    void listenerAcksSuccessWithoutRequeueAndDropsUnparseableBodies() throws Exception {
        SafetyScanService svc = mock(SafetyScanService.class);
        SafetyScanPublisher pub = mock(SafetyScanPublisher.class);
        SafetyScanListener l = new SafetyScanListener(svc, pub, mapper);
        when(svc.scan(any())).thenReturn(SafetyScanService.Result.DONE);
        l.onScan(body(new SafetyScanMessage(id, 1, false)));
        verifyNoInteractions(pub);
        l.onScan(MessageBuilder.withBody("not json".getBytes()).build());
        l.onScan(body(java.util.Map.of("unknown", "x")));   // no asset id
        verify(svc, times(1)).scan(any());
    }
}
