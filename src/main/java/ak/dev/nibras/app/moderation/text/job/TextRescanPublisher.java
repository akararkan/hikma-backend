package ak.dev.nibras.app.moderation.text.job;

import ak.dev.nibras.app.moderation.text.service.RescanSink;
import ak.dev.nibras.app.moderation.text.service.TextModMetrics;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageBuilder;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.nio.charset.StandardCharsets;
import java.util.UUID;

import static ak.dev.nibras.app.rabbitmq.constants.RabbitMQConstants.IRC_EXCHANGE;

/**
 * Sends {@code {entityType, entityRef, decisionId}} (ids only, never text) to the rescan lane after the surrounding transaction commits, and never
 * throws: a lost message is counted and the nightly sweep sends it again. A plain JSON body, so no type header and no change to the shared
 * converter's trusted packages.
 */
@Slf4j
@Component
public class TextRescanPublisher implements RescanSink {

    private final RabbitTemplate rabbit;
    private final ObjectMapper mapper;
    private final TextModMetrics metrics;

    public TextRescanPublisher(RabbitTemplate rabbit, ObjectMapper mapper, TextModMetrics metrics) {
        this.rabbit = rabbit;
        this.mapper = mapper;
        this.metrics = metrics;
    }

    @Override
    public void request(String entityType, String entityRef, UUID decisionId) {
        if (entityType == null || entityRef == null || decisionId == null) return;
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    send(entityType, entityRef, decisionId);
                }
            });
        } else {
            send(entityType, entityRef, decisionId);
        }
    }

    void send(String entityType, String entityRef, UUID decisionId) {
        try {
            ObjectNode n = mapper.createObjectNode().put("entityType", entityType).put("entityRef", entityRef).put("decisionId", decisionId.toString());
            MessageProperties p = new MessageProperties();
            p.setContentType(MessageProperties.CONTENT_TYPE_JSON);
            Message m = MessageBuilder.withBody(n.toString().getBytes(StandardCharsets.UTF_8)).andProperties(p).build();
            rabbit.send(IRC_EXCHANGE, TextRescanQueueConfig.KEY, m);
            metrics.count("rescan.queued");
        } catch (Exception e) {
            metrics.count("rescan.lost");
            log.warn("[MODTEXT] a rescan could not be queued ({}); the nightly sweep will send it again", e.getClass().getSimpleName());
        }
    }
}
