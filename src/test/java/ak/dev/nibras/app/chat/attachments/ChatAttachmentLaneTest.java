package ak.dev.nibras.app.chat.attachments;

import ak.dev.nibras.app.chat.extras.ChatExtrasProperties;
import ak.dev.nibras.app.rabbitmq.constants.RabbitMQConstants;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.AmqpRejectAndDontRequeueException;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.rabbit.core.RabbitTemplate;

import java.nio.charset.StandardCharsets;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** BF1: the chat attachment worker lane — claim, process, release, retry queues, in-process fallback. */
class ChatAttachmentLaneTest {

    ChatExtrasProperties extras = new ChatExtrasProperties();
    ChatAttachmentStore store = mock(ChatAttachmentStore.class);
    ChatAttachmentProcessor processor = mock(ChatAttachmentProcessor.class);
    RabbitTemplate rabbit = mock(RabbitTemplate.class);
    ChatAttachmentLane lane;
    final UUID id = UUID.randomUUID();

    @BeforeEach
    void setUp() { lane = new ChatAttachmentLane(extras, store, processor, rabbit, new SimpleMeterRegistry()); }

    private ChatAttachment withAttempts(int n) {
        return new ChatAttachment(id, UUID.randomUUID(), UUID.randomUUID(), null, AttachmentKind.FILE, AttachmentState.PROCESSING,
                "a.pdf", "application/pdf", 1L, 1L, null, "k", null, null, null, null, null, false, null, null, null, null, null,
                n, true, null, null, null, null);
    }

    @Test
    void dispatchPublishesToTheProcessQueue() {
        assertTrue(lane.dispatch(id));
        verify(rabbit).send(eq(RabbitMQConstants.IRC_EXCHANGE), eq(ChatAttachmentLane.PROCESS_KEY), any(Message.class));
    }

    @Test
    void laneOffMeansRunInProcess() {
        extras.getWorkerLane().setEnabled(false);
        assertFalse(lane.dispatch(id));
        verifyNoInteractions(rabbit);
    }

    @Test
    void brokerDownFallsBackInProcessUnlessThatIsSwitchedOff() {
        doThrow(new RuntimeException("connection refused")).when(rabbit).send(anyString(), anyString(), any(Message.class));
        assertFalse(lane.dispatch(id), "fallback on: the caller runs it now");
        extras.getWorkerLane().setFallbackInProcess(false);
        assertTrue(lane.dispatch(id), "fallback off: left PROCESSING for the sweeper");
    }

    @Test
    void aClaimedJobIsProcessedAndReleased() {
        when(store.claim(eq(id), anyString(), anyInt())).thenReturn(true);
        when(processor.process(id)).thenReturn(ChatAttachmentProcessor.Outcome.READY);
        assertEquals(ChatAttachmentProcessor.Outcome.READY, lane.handle(id));
        verify(store).releaseClaim(eq(id), anyString());
        verify(rabbit, never()).send(anyString(), anyString(), any(Message.class));
    }

    @Test
    void aJobAnotherWorkerHoldsIsSkippedNotRunTwice() {
        when(store.claim(eq(id), anyString(), anyInt())).thenReturn(false);
        assertEquals(ChatAttachmentProcessor.Outcome.SKIPPED, lane.handle(id));
        verify(processor, never()).process(any());
    }

    @Test
    void aTransientFailureGoesToTheRetryQueueOfThatAttempt() {
        when(store.claim(eq(id), anyString(), anyInt())).thenReturn(true);
        when(processor.process(id)).thenReturn(ChatAttachmentProcessor.Outcome.RETRY);
        when(store.find(id)).thenReturn(Optional.of(withAttempts(2)));
        lane.handle(id);
        verify(rabbit).send(eq(RabbitMQConstants.IRC_EXCHANGE), eq("chat.attachment.retry.1"), any(Message.class));
        verify(store).releaseClaim(eq(id), anyString());
    }

    @Test
    void theClaimIsReleasedEvenWhenProcessingCrashes() {
        when(store.claim(eq(id), anyString(), anyInt())).thenReturn(true);
        when(processor.process(id)).thenThrow(new IllegalStateException("boom"));
        Message m = new Message(id.toString().getBytes(StandardCharsets.UTF_8), new MessageProperties());
        assertThrows(AmqpRejectAndDontRequeueException.class, () -> lane.onJob(m), "a crash is dead-lettered, never looped");
        verify(store).releaseClaim(eq(id), anyString());
    }

    @Test
    void anUnreadableMessageIsDroppedQuietly() {
        lane.onJob(new Message("not-a-uuid".getBytes(StandardCharsets.UTF_8), new MessageProperties()));
        verifyNoInteractions(store, processor);
    }

    @Test
    void retryIndexGrowsThenStaysOnTheLongestDelay() {
        assertEquals(0, ChatAttachmentLane.retryIndex(1, 3));
        assertEquals(1, ChatAttachmentLane.retryIndex(2, 3));
        assertEquals(2, ChatAttachmentLane.retryIndex(3, 3));
        assertEquals(2, ChatAttachmentLane.retryIndex(9, 3));
        assertEquals(0, ChatAttachmentLane.retryIndex(0, 3));
    }
}
