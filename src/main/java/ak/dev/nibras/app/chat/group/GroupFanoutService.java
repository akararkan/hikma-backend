package ak.dev.nibras.app.chat.group;

import ak.dev.nibras.app.chat.dto.response.MessageResponse;
import ak.dev.nibras.app.chat.entity.Conversation;
import ak.dev.nibras.app.chat.service.ChatNotificationService;
import ak.dev.nibras.app.rabbitmq.constants.RabbitMQConstants;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageBuilder;
import org.springframework.amqp.core.MessageDeliveryMode;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.core.task.TaskExecutor;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * The scale half of group messaging (spec §7.8): a message is stored ONCE, mention badges are one SQL statement, and
 * notification bells for big groups are published as BATCH jobs to a queue and delivered by a worker — never looped
 * inside the sender's request.
 *
 * <p>If the broker is unreachable the batches fall back to the application's async executor: a bell is never worth
 * failing a send over, and never worth blocking one for.</p>
 */
@Slf4j
@Service
public class GroupFanoutService {

    public static final String BELL_KEY = "chat.fanout.bell";
    public static final String QUEUE = "irc.queue.chat.fanout";

    public record FanoutJob(String kind, UUID conversationId, UUID senderId, String senderLabel, String preview,
                            List<UUID> recipients) {}

    private final GroupProperties props;
    private final GroupStore store;
    private final ChatNotificationService notifications;
    private final RabbitTemplate rabbit;
    private final ObjectMapper mapper;
    private final TaskExecutor executor;
    private final MeterRegistry meters;

    public GroupFanoutService(GroupProperties props, GroupStore store, ChatNotificationService notifications,
                              RabbitTemplate rabbit, ObjectMapper mapper,
                              @Qualifier("taskExecutor") TaskExecutor taskExecutor, MeterRegistry meters) {
        this.props = props; this.store = store; this.notifications = notifications; this.rabbit = rabbit;
        this.mapper = mapper; this.executor = taskExecutor; this.meters = meters;
    }

    /**
     * After a group message is delivered: bump the mention badges (one UPDATE for the whole set) and ring the bells of
     * {@code @everyone}. A message that mentions specific people is already handled by the legacy mention bells.
     */
    public void afterSend(Conversation c, UUID senderId, MessageResponse resp, String preview, boolean silent,
                          Collection<UUID> readableRecipients) {
        if (!props.isEnabled() || resp == null) return;
        boolean everyone = GroupRules.mentionsEveryone(resp.body());
        Set<UUID> targets = new HashSet<>();
        if (everyone) {
            readableRecipients.stream().filter(id -> !id.equals(senderId)).forEach(targets::add);
        } else if (resp.mentions() != null) {
            Set<UUID> members = Set.copyOf(readableRecipients);
            for (UUID m : resp.mentions()) if (!m.equals(senderId) && members.contains(m)) targets.add(m);
        }
        if (!targets.isEmpty()) {
            try { store.bumpMentions(c.getId(), targets, resp.messageId()); }
            catch (Exception e) { log.warn("[GROUP] mention badge update failed for {}: {}", c.getId(), e.getMessage()); }
        }
        if (everyone && !silent) {
            enqueueBells("MENTION", c.getId(), senderId, label(resp), preview, new ArrayList<>(targets));
        }
    }

    /** Splits {@code recipients} into batches and queues them. Public so the dispatcher can route a big group's generic bells here too. */
    public void enqueueBells(String kind, UUID cid, UUID senderId, String senderLabel, String preview, List<UUID> recipients) {
        if (recipients.isEmpty()) return;
        int size = props.getFanoutBatchSize();
        for (int i = 0; i < recipients.size(); i += size) {
            FanoutJob job = new FanoutJob(kind, cid, senderId, senderLabel, preview,
                    List.copyOf(recipients.subList(i, Math.min(recipients.size(), i + size))));
            publishOrRunLocally(job);
        }
    }

    private void publishOrRunLocally(FanoutJob job) {
        try {
            MessageProperties mp = new MessageProperties();
            mp.setContentType("application/json");
            mp.setContentEncoding(StandardCharsets.UTF_8.name());
            mp.setDeliveryMode(MessageDeliveryMode.PERSISTENT);
            Message m = MessageBuilder.withBody(mapper.writeValueAsBytes(job)).andProperties(mp).build();
            rabbit.send(RabbitMQConstants.IRC_EXCHANGE, BELL_KEY, m);
            meters.counter("chat.fanout.batches", "path", "queue").increment();
        } catch (Exception e) {
            meters.counter("chat.fanout.batches", "path", "local").increment();
            log.warn("[GROUP] fan-out queue unavailable, delivering batch locally: {}", e.getMessage());
            executor.execute(() -> deliver(job));
        }
    }

    @RabbitListener(queues = QUEUE)
    public void onJob(Message message) {
        try {
            deliver(mapper.readValue(message.getBody(), FanoutJob.class));
        } catch (java.io.IOException bad) {
            log.warn("[GROUP] dropping unreadable fan-out job: {}", bad.getMessage());   // would never parse on a retry
        }
    }

    /** One batch: every recipient gets their bell; one failure never costs the rest of the batch. */
    void deliver(FanoutJob job) {
        int ok = 0;
        for (UUID r : job.recipients()) {
            try {
                if ("MENTION".equals(job.kind())) {
                    notifications.notifyMessageMention(r, job.senderId(), job.conversationId(), job.senderLabel(), job.preview());
                } else {
                    notifications.notifyNewMessage(r, job.senderId(), job.conversationId(), job.senderLabel(), job.preview());
                }
                ok++;
            } catch (Exception e) {
                log.debug("[GROUP] bell to {} failed: {}", r, e.getMessage());
            }
        }
        meters.counter("chat.fanout.delivered").increment(ok);
    }

    private static String label(MessageResponse r) {
        return r.senderUsername() != null ? "@" + r.senderUsername() : "Someone";
    }

    /** Splits a list into consecutive batches (exposed for tests). */
    public static <T> List<List<T>> batches(List<T> items, int size) {
        List<List<T>> out = new ArrayList<>();
        for (int i = 0; i < items.size(); i += size) out.add(items.subList(i, Math.min(items.size(), i + size)));
        return out;
    }
}
