package ak.dev.nibras.app.guest.events;

import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageDeliveryMode;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * Publishes purge events on the topic exchange. After the surrounding transaction commits (or at once when there is none), on a small daemon
 * thread, so the original action never waits for the broker and an unreachable broker only costs a debug line. Never throws.
 */
@Slf4j
@Component
public class RabbitGuestPurgePublisher implements GuestVisibilityChangedPublisher {

    static final String EXCHANGE = "irc.topic.exchange";

    private final RabbitTemplate rabbit;
    private final ObjectMapper mapper;
    private final String key;
    private final ThreadPoolExecutor pool = new ThreadPoolExecutor(1, 1, 30, TimeUnit.SECONDS, new ArrayBlockingQueue<>(1000),
            r -> { Thread t = new Thread(r, "guest-purge-publisher"); t.setDaemon(true); return t; }, new ThreadPoolExecutor.DiscardPolicy());

    public RabbitGuestPurgePublisher(RabbitTemplate rabbit, ObjectMapper mapper, @Qualifier("guestPurgeKey") String key) {
        this.rabbit = rabbit; this.mapper = mapper; this.key = key;
    }

    @Override public void guestVisibilityChanged(UUID userId) { publish("user", userId); }

    @Override public void postVisibilityChanged(UUID postId) { publish("post", postId); }

    @Override public void mediaAssetChanged(UUID assetId) { publish("asset", assetId); }

    private void publish(String type, UUID id) {
        if (id == null) return;
        try {
            Runnable send = () -> pool.execute(() -> sendNow(type, id, 0));
            if (TransactionSynchronizationManager.isSynchronizationActive()) {
                TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                    @Override public void afterCommit() { send.run(); }
                });
            } else {
                send.run();
            }
        } catch (Exception e) {
            log.debug("[GUEST] purge event not queued: {}", e.getClass().getSimpleName());
        }
    }

    void sendNow(String type, UUID id, int attempt) {
        try {
            rabbit.send(EXCHANGE, key, message(type, id, attempt));
        } catch (Exception e) {
            log.debug("[GUEST] purge event not sent: {}", e.getClass().getSimpleName());
        }
    }

    /** Re-publish for the consumer's retry ladder. */
    public void sendRaw(String routingKey, String type, UUID id, int attempt) {
        rabbit.send(EXCHANGE, routingKey, message(type, id, attempt));
    }

    private Message message(String type, UUID id, int attempt) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("type", type);
        body.put("id", id.toString());
        body.put("attempt", attempt);
        body.put("ts", System.currentTimeMillis());
        try {
            MessageProperties mp = new MessageProperties();
            mp.setContentType("application/json");
            mp.setDeliveryMode(MessageDeliveryMode.PERSISTENT);
            return new Message(mapper.writeValueAsBytes(body), mp);
        } catch (Exception e) {
            throw new IllegalStateException("purge message");
        }
    }
}
