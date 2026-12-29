package ak.dev.nibras.app.feed.reels;

import ak.dev.nibras.app.feed.reels.ReelDtos.QueuedEvent;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.stereotype.Component;

/**
 * Consumes {@code feed.reels.view.events}. Idempotent: replays are no-ops ({@link ReelEventService#process}). A body
 * that cannot be parsed is dropped (poison messages must not loop); an infrastructure failure propagates so the
 * listener container's retry / dead-letter policy applies.
 */
@Slf4j
@Component
public class ReelEventConsumer {

    private final ReelEventService events;
    private final ObjectMapper mapper;

    public ReelEventConsumer(ReelEventService events, ObjectMapper mapper) {
        this.events = events; this.mapper = mapper;
    }

    @RabbitListener(queues = ReelMessagingConfig.QUEUE, containerFactory = "rabbitListenerContainerFactory")
    public void on(Message message) throws Exception {
        QueuedEvent q;
        try {
            q = mapper.readValue(message.getBody(), QueuedEvent.class);
        } catch (Exception e) {
            log.warn("[REELS-EVENT] dropping unparseable event: {}", e.getMessage());
            return;
        }
        if (q == null || q.event() == null || q.userId() == null) return;
        events.process(q);
    }
}
