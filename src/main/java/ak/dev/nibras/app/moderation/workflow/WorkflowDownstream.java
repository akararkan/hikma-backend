package ak.dev.nibras.app.moderation.workflow;

import ak.dev.nibras.app.moderation.safety.MediaHoldService;
import ak.dev.nibras.app.user.service.NotificationService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.UUID;

/**
 * Step 04 "DECISION / ROUTE" side effects, in one place so the automatic path, the moderator path and the appeal path
 * cannot drift apart:
 *
 * <ul>
 *   <li><b>APPROVED → publish</b>: lift the hold immediately on this instance, release the posts waiting for the asset
 *       (follower fan-out, search index — {@link PostPublicationGate}).</li>
 *   <li><b>REVIEW → moderator</b>: the owner is told once that the file is under review.</li>
 *   <li><b>REJECTED → restrict</b>: the file stays private, waiting posts are rejected, the owner gets a generic notice
 *       that points to the appeal. Never the reason, never a score.</li>
 * </ul>
 *
 * Only ENFORCE has side effects; SHADOW records and changes nothing. Never throws: a notification or a post
 * hiccup must not undo a decision that is already stored (the sweeper reconciles waiting posts).
 */
@Slf4j
@Component
public class WorkflowDownstream {

    static final String TITLE_REJECTED = "A file was restricted";
    static final String BODY_REJECTED = "A file you uploaded was restricted because it may not follow our content rules. "
            + "You can ask for another look from the media's status screen.";
    static final String TITLE_REVIEW = "A file is under review";
    static final String BODY_REVIEW = "A file you uploaded is being reviewed by our team. It stays private until the review is finished.";
    static final String TITLE_APPROVED = "Your file was approved";
    static final String BODY_APPROVED = "A file that was under review has been approved and is now visible.";

    private final WorkflowProperties props;
    private final MediaHoldService holds;
    private final PostPublicationGate postGate;
    private final NotificationService notifications;

    public WorkflowDownstream(WorkflowProperties props, MediaHoldService holds, PostPublicationGate postGate, NotificationService notifications) {
        this.props = props; this.holds = holds; this.postGate = postGate; this.notifications = notifications;
    }

    private QuarantineVault vault;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void attachVault(QuarantineVault vault) { this.vault = vault; }

    /** Research papers and answers held for their media (post-style hold); optional so older wiring/tests stay valid. */
    private ContentMediaGate contentGate;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void attachContentGate(ContentMediaGate gate) { this.contentGate = gate; }

    public void approved(UUID assetId, UUID ownerId, boolean wasHeld) {
        if (!props.getMode().enforcing()) return;
        // BUCKET-mode CDN: the objects go back to their public keys BEFORE the approval is announced (and the sweeper
        // finishes a release that failed). Until then the server still reads them from quarantine/.
        if (vault != null) safe("release vault", () -> vault.release(assetId));
        holds.invalidate(assetId);
        safe("release posts", () -> postGate.onAssetApproved(assetId));
        if (contentGate != null) safe("release research / answers", () -> contentGate.onAssetApproved(assetId));
        if (wasHeld) safe("notify approved", () -> notifications.sendSystemNotification(ownerId, TITLE_APPROVED, BODY_APPROVED));
    }

    public void underReview(UUID assetId, UUID ownerId) {
        if (!props.getMode().enforcing()) return;
        holds.invalidate(assetId);
        safe("notify review", () -> notifications.sendSystemNotification(ownerId, TITLE_REVIEW, BODY_REVIEW));
    }

    public void rejected(UUID assetId, UUID ownerId) {
        if (!props.getMode().enforcing()) return;
        holds.invalidate(assetId);
        safe("reject posts", () -> postGate.onAssetRejected(assetId));
        if (contentGate != null) safe("reject research / answers", () -> contentGate.onAssetRejected(assetId));
        safe("notify rejected", () -> notifications.sendSystemNotification(ownerId, TITLE_REJECTED, BODY_REJECTED));
    }

    /** Hold changed without a user-facing outcome (retry, scan failure): only the cache needs to know. */
    public void changed(UUID assetId) { holds.invalidate(assetId); }

    private void safe(String what, Runnable r) {
        if (r == null) return;
        try { r.run(); } catch (Exception e) { log.warn("[MOD-WF] downstream step '{}' failed: {}", what, e.getMessage()); }
    }
}
