package ak.dev.nibras.app.media.image;

import ak.dev.nibras.app.media.image.ImageModel.ResultMessage;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.stereotype.Component;

/**
 * Consumes the worker's results. The body is plain JSON from a Node process (no Spring type header), so it is
 * parsed by hand. A message that cannot be parsed is dropped with a log line rather than redelivered forever: it
 * would never parse on a second try, and the sweeper recovers any image that is genuinely stuck.
 */
@Slf4j
@Component
public class ImageResultConsumer {

    private final ImageResultService results;
    private final ObjectMapper mapper;

    public ImageResultConsumer(ImageResultService results, ObjectMapper mapper) {
        this.results = results;
        this.mapper = mapper.copy().configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);
    }

    @RabbitListener(queues = ImageQueueConfig.RESULT_QUEUE)
    public void onResult(Message message) {
        try {
            ResultMessage msg = mapper.readValue(message.getBody(), ResultMessage.class);
            results.apply(msg);
        } catch (java.io.IOException bad) {
            log.warn("[IMAGE] dropping unreadable result message: {}", bad.getMessage());
        }
        // Any other exception propagates: the container retries, and the broker's own limits apply — apply() is idempotent.
    }
}
