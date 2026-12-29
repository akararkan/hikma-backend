package ak.dev.nibras.app.moderation.image;

import ak.dev.nibras.app.media.event.MediaEventPublisher;
import ak.dev.nibras.app.moderation.entity.ModerationCase;
import ak.dev.nibras.app.moderation.enums.ModeratedEntityType;
import ak.dev.nibras.app.moderation.service.ModerationApplier;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.UUID;

/**
 * Applies an admin's verdict on a {@link ModeratedEntityType#MEDIA_IMAGE} case
 * from the review queue (docs/moderation/image-moderation.md).
 *
 * <p>Review-band images publish immediately (availability first for the
 * uncertain middle), so approve is a no-op — the asset is already visible.
 * Reject deletes the whole media asset (every rendition + rows) through the
 * async delete queue, which is idempotent: re-driving a reject for an
 * already-deleted asset is a harmless no-op, exactly what the sweeper's
 * re-apply contract requires.</p>
 *
 * <p>Deliberately only the asset is touched, not the post/story/message that
 * embeds it — the embedding entity keeps its text and its other media, and its
 * stored URL simply goes dead. Taking down the whole post over one flagged
 * image is an editorial decision that belongs to a human, via the existing
 * content-moderation admin tools.</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class MediaImageModerationApplier implements ModerationApplier {

    private final MediaEventPublisher eventPublisher;
    /** Keeps the second-opinion hold (media_moderation) in step with the human verdict. */
    private final ak.dev.nibras.app.moderation.safety.SafetyReviewService safetyReview;
    /** Quarantine workflow: a person's verdict on a workflow asset goes through its state machine (restrict, not delete). */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private ak.dev.nibras.app.moderation.workflow.WorkflowDecisionService workflowDecisions;

    @Override
    public ModeratedEntityType supports() {
        return ModeratedEntityType.MEDIA_IMAGE;
    }

    @Override
    public void onApproved(ModerationCase moderationCase) {
        // Already public — nothing to flip. A second-opinion HOLD, if any, is lifted by this human decision.
        UUID assetId = parseAssetId(moderationCase.getEntityRef());
        if (assetId != null && workflowDecisions != null && workflowDecisions.handles(assetId)) {
            workflowDecisions.onCaseDecision(assetId, true, moderationCase.getDecidedBy());
            return;
        }
        if (assetId != null) safetyReview.onHumanDecision(assetId, true, moderationCase.getDecidedBy());
    }

    @Override
    public void onRejected(ModerationCase moderationCase) {
        UUID assetId = parseAssetId(moderationCase.getEntityRef());
        if (assetId == null) {
            log.warn("[MODERATION-IMG] reject for case {} has non-UUID entityRef '{}' — nothing to delete",
                    moderationCase.getId(), moderationCase.getEntityRef());
            return;
        }
        if (workflowDecisions != null && workflowDecisions.handles(assetId)) {
            // Restricted, not deleted: it stays private and appealable until the retention sweep purges it.
            workflowDecisions.onCaseDecision(assetId, false, moderationCase.getDecidedBy());
            return;
        }
        safetyReview.onHumanDecision(assetId, false, moderationCase.getDecidedBy());
        eventPublisher.publishDeleteAsset(assetId);
        log.info("[MODERATION-IMG] rejected image asset {} queued for deletion (case {})",
                assetId, moderationCase.getId());
    }

    private static UUID parseAssetId(String entityRef) {
        try {
            return UUID.fromString(entityRef);
        } catch (Exception ex) {
            return null;
        }
    }
}
