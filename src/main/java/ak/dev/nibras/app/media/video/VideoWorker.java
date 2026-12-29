package ak.dev.nibras.app.media.video;

import ak.dev.nibras.app.rabbitmq.constants.RabbitMQConstants;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PostConstruct;
import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageBuilder;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.UUID;

/**
 * The worker ROLE (spec §2): consumes the video lanes and runs FFmpeg. Active only when {@code nibras.video.worker.enabled=true}
 * (environment {@code NIBRAS_VIDEO_WORKER_ENABLED=true}) — an API-only instance never encodes. The same jar deploys as both
 * (see docs/media/VIDEO_COMPRESSION.md), with CPU / RAM / tmp limits on the worker container.
 *
 * <p>Retry policy: the message is acknowledged whatever happens (an exception would requeue it immediately and spin);
 * a transient failure is re-published to {@code video.retry.{lane}.{n}} (TTL backoff, then back to the lane), and after
 * {@code retry.max-attempts} to the dead-letter queue with the failure code. Permanent failures never reach here — the
 * processor records them as REJECTED.</p>
 */
@Slf4j
@Component
@ConditionalOnProperty(prefix = "nibras.video.worker", name = "enabled", havingValue = "true")
public class VideoWorker {

    private final VideoJobProcessor processor;
    private final VideoJobPublisher publisher;
    private final VideoProperties props;
    private final VideoEngine engine;
    private final ObjectMapper mapper;
    private final MeterRegistry meters;
    private final String workerId = "vw-" + UUID.randomUUID().toString().substring(0, 8);

    public VideoWorker(VideoJobProcessor processor, VideoJobPublisher publisher, VideoProperties props, VideoEngine engine,
                       ObjectMapper mapper, MeterRegistry meters) {
        this.processor = processor; this.publisher = publisher; this.props = props; this.engine = engine; this.mapper = mapper; this.meters = meters;
    }

    @PostConstruct
    void check() {
        engine.requireCapabilities();           // fail fast: a worker without libx264 / libvmaf must not start consuming
        log.info("[VIDEO-WORKER] {} up: fast={} enhance={} promotion={}", workerId, props.getWorker().getFastWorkers(),
                props.getWorker().getEnhanceWorkers(), props.getWorker().getPromotionWorkers());
    }

    @RabbitListener(autoStartup = "true", queues = VideoQueueConfig.FAST_QUEUE, concurrency = "${nibras.video.worker.fast-workers:1}")
    public void fast(Message m) { handle(m); }

    @RabbitListener(autoStartup = "true", queues = VideoQueueConfig.ENHANCE_QUEUE, concurrency = "${nibras.video.worker.enhance-workers:1}")
    public void enhance(Message m) { handle(m); }

    @RabbitListener(autoStartup = "true", queues = VideoQueueConfig.PROMOTION_QUEUE, concurrency = "${nibras.video.worker.promotion-workers:1}")
    public void promotion(Message m) { handle(m); }

    void handle(Message m) {
        VideoJob job;
        try {
            job = mapper.readValue(m.getBody(), VideoJob.class);
        } catch (Exception e) {
            log.warn("[VIDEO-WORKER] unreadable message dropped: {}", e.getMessage());
            return;
        }
        try {
            processor.process(job, workerId);
        } catch (VideoFailure f) {
            retryOrDie(job, f);
        } catch (Exception e) {
            retryOrDie(job, VideoFailure.transientFailure("UNEXPECTED", e.toString(), e));
        }
    }

    private void retryOrDie(VideoJob job, VideoFailure f) {
        int next = job.attempt() + 1;
        meters.counter("video.jobs.failed", "lane", job.lane(), "code", f.code()).increment();
        try {
            if (next > props.getRetry().getMaxAttempts() || next > VideoQueueConfig.RETRY_TTL_SECONDS.length) {
                log.error("[VIDEO-WORKER] {} {} dead-lettered after {} attempts: {} — {}", job.lane(), job.videoId(), job.attempt(), f.code(), f.getMessage());
                byte[] body = mapper.writeValueAsBytes(new VideoJob(job.videoId(), job.lane(), job.processingVersion(), job.configHash(), next));
                publisher.sendRaw(VideoQueueConfig.DEAD_KEY, body);
                meters.counter("video.jobs.dead", "lane", job.lane(), "code", f.code()).increment();
                return;
            }
            log.warn("[VIDEO-WORKER] {} {} failed ({}), retry {} in {}s: {}", job.lane(), job.videoId(), f.code(), next,
                    VideoQueueConfig.RETRY_TTL_SECONDS[next - 1], f.getMessage());
            byte[] body = mapper.writeValueAsBytes(new VideoJob(job.videoId(), job.lane(), job.processingVersion(), job.configHash(), next));
            publisher.sendRaw(VideoQueueConfig.retryKey(job.lane(), next), body);
        } catch (Exception e) {
            log.error("[VIDEO-WORKER] could not schedule a retry for {}: {} — the sweeper will pick it up", job.videoId(), e.getMessage());
        }
    }
}
