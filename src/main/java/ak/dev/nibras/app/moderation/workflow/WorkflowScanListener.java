package ak.dev.nibras.app.moderation.workflow;

import ak.dev.nibras.app.rabbitmq.constants.RabbitMQConstants;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.stereotype.Component;

/**
 * Consumer of the scan queue. All real failure handling lives in {@link WorkflowScanService#process} (it never throws);
 * this class only parses. A body that cannot be parsed would never parse on a second try, so it goes to the DLQ — kept for
 * a human to look at, never silently dropped.
 */
@Slf4j
@Component
public class WorkflowScanListener {

    private final WorkflowScanService service;
    private final RabbitTemplate rabbit;
    private final ObjectMapper mapper;

    public WorkflowScanListener(WorkflowScanService service, RabbitTemplate rabbit, ObjectMapper mapper) {
        this.service = service;
        this.rabbit = rabbit;
        this.mapper = mapper.copy().configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);
    }

    @RabbitListener(queues = WorkflowQueueConfig.SCAN_QUEUE, containerFactory = "workflowListenerContainerFactory",
            autoStartup = "#{'${nibras.moderation.workflow.mode:OFF}'.toUpperCase() != 'OFF'}")
    public void onScan(Message message) {
        WorkflowScanMessage m;
        try {
            m = mapper.readValue(message.getBody(), WorkflowScanMessage.class);
        } catch (java.io.IOException bad) {
            log.warn("[MOD-WF] unreadable scan message → DLQ: {}", bad.getMessage());
            rabbit.send(RabbitMQConstants.IRC_EXCHANGE, WorkflowQueueConfig.DEAD_KEY, message);
            return;
        }
        service.process(m);
    }
}
