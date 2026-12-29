package ak.dev.nibras.app.moderation.safety;

import ak.dev.nibras.app.common.exception.AppException;
import ak.dev.nibras.app.common.messages.MediaMessages;
import ak.dev.nibras.app.media.entity.MediaAsset;
import ak.dev.nibras.app.media.enums.MediaKind;
import ak.dev.nibras.app.media.enums.MediaSurface;
import ak.dev.nibras.app.media.repository.MediaAssetRepository;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

/**
 * The single hook the upload path calls after an asset exists (see {@code MediaIngestService}). <b>Inert unless the
 * layer is enabled</b>: {@code props.active()} false ⇒ returns immediately, no query, no queue, no behaviour change.
 *
 * <p>Enrolment only happens when the {@link ExecutionPlanner} says ShieldGemma 2 will look at the item — an item that
 * never reaches the second model has nothing to add to the existing synchronous gate and creates no row.</p>
 */
@Slf4j
@Service
public class SafetyIntake {

    private final ShieldGemmaProperties props;
    private final FusionProperties fusion;
    private final MediaModerationStore store;
    private final SafetyScanPublisher publisher;
    private final MediaAssetRepository assets;
    private final MeterRegistry meters;
    private ak.dev.nibras.app.moderation.workflow.WorkflowProperties workflow;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void attachWorkflow(ak.dev.nibras.app.moderation.workflow.WorkflowProperties workflow) { this.workflow = workflow; }

    public SafetyIntake(ShieldGemmaProperties props, FusionProperties fusion, MediaModerationStore store,
                        SafetyScanPublisher publisher, MediaAssetRepository assets, MeterRegistry meters) {
        this.props = props; this.fusion = fusion; this.store = store; this.publisher = publisher; this.assets = assets; this.meters = meters;
    }

    /**
     * @param firstScore the first model's nsfw score already computed by the upload gate (null if not scored)
     * @throws AppException 503 only when the surface REQUIRES the second opinion (hold-until-scanned) and enrolment
     *         itself failed — fail closed: an avatar that cannot be queued for scanning is not published
     */
    public void enroll(UUID assetId, UUID ownerId, MediaSurface surface, MediaKind kind, Double firstScore) {
        if (!props.active() || assetId == null) return;
        if (workflow != null && workflow.getMode().active()) return;   // the quarantine workflow owns scanning (it calls the same models)
        if (kind != MediaKind.IMAGE && kind != MediaKind.VIDEO) return;
        String key = surface.configKey();
        Band band = firstScore == null ? null : fusion.toConfig().firstThresholds(key).band(firstScore);
        ExecutionPlan plan = ExecutionPlanner.plan(props.getMode(), key, band, false, ThreadLocalRandom.current().nextDouble(), props);
        meters.counter("safety.plan", "mode", props.getMode().name(), "surface", key, "run", String.valueOf(plan.runSg2()), "reason", plan.reason()).increment();
        if (!plan.runSg2()) return;
        try {
            if (store.insertIfAbsent(assetId, ownerId, key, kind.name(), props.getMode(), plan.enforcing(), plan.holdUntilScanned(), false, firstScore, plan)) {
                publisher.publishScan(assetId, false, plan.holdUntilScanned());
            }
        } catch (Exception e) {
            meters.counter("safety.enroll.failed", "surface", key).increment();
            if (plan.holdUntilScanned()) {
                log.error("[SAFETY] cannot enrol required-surface asset {} — refusing the upload (fail closed): {}", assetId, e.getMessage());
                throw new AppException(MediaMessages.MEDIA_MODERATION_UNAVAILABLE_MSG, HttpStatus.SERVICE_UNAVAILABLE,
                        MediaMessages.MEDIA_MODERATION_UNAVAILABLE);
            }
            log.warn("[SAFETY] could not enrol {} for the second opinion: {}", assetId, e.getMessage());
        }
    }

    /**
     * Re-check an existing asset (a user report, or an admin rescan): spec §5.2 "Reported media — always". Creates the
     * row from the asset itself when it was never enrolled (surface defaults to post-media).
     *
     * @return false when the layer is inactive or the asset is unknown / not scannable
     */
    public boolean recheck(UUID assetId, boolean reported) {
        if (!props.active()) return false;
        if (store.find(assetId).isEmpty()) {
            MediaAsset a = assets.findById(assetId).orElse(null);
            if (a == null || a.getType() == null) return false;
            MediaKind kind = a.getType() == ak.dev.nibras.app.media.enums.MediaAssetType.IMAGE ? MediaKind.IMAGE
                    : a.getType().isVideo() ? MediaKind.VIDEO : null;
            if (kind == null) return false;
            ExecutionPlan plan = new ExecutionPlan(true, props.getMode().enforcing(), props.getMode().enforcing(), false, "RECHECK");
            store.insertIfAbsent(assetId, a.getOwnerId(), "post-media", kind.name(), props.getMode(), plan.enforcing(), false, reported, null, plan);
        } else if (reported) {
            store.markReported(assetId);
        }
        publisher.publishScan(assetId, true, true);
        meters.counter("safety.recheck", "reported", String.valueOf(reported)).increment();
        return true;
    }
}
