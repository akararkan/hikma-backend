package ak.dev.nibras.app.moderation.workflow;

import ak.dev.nibras.app.common.exception.BadRequestException;
import ak.dev.nibras.app.common.exception.ForbiddenException;
import ak.dev.nibras.app.common.exception.ResourceNotFoundException;
import ak.dev.nibras.app.media.config.MediaProperties;
import ak.dev.nibras.app.media.entity.MediaAsset;
import ak.dev.nibras.app.media.enums.MediaKind;
import ak.dev.nibras.app.media.enums.MediaSurface;
import ak.dev.nibras.app.media.repository.MediaAssetRepository;
import ak.dev.nibras.app.moderation.safety.MediaHoldService;
import ak.dev.nibras.app.moderation.workflow.WorkflowStore.WRow;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PostConstruct;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Entry points of the quarantine workflow that are not the scan itself:
 *
 * <ul>
 *   <li>{@link #intake} — step 01/02: an upload exists → PENDING_SCAN + job + outbox event + audit row, atomically;</li>
 *   <li>{@link #status} — what the owner / a moderator may see (never raw scores);</li>
 *   <li>{@link #openAppeal} — the owner contests a rejection;</li>
 *   <li>{@link #backfill} — grandfather legacy assets and enrol orphans.</li>
 * </ul>
 */
@Slf4j
@Service
public class ModerationWorkflowService {

    /** What a caller may know about an asset. {@code isPublic} = its URLs currently serve to everyone. */
    public record StatusView(UUID assetId, WorkflowStatus status, String publicReason, boolean isPublic, String appealStatus,
                             boolean canAppeal, OffsetDateTime appealDeadline, OffsetDateTime updatedAt, boolean workflow) {
        public Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", assetId);
            m.put("status", status.name());
            m.put("reason", publicReason);
            m.put("public", isPublic);
            m.put("appeal", Map.of("status", appealStatus, "canAppeal", canAppeal, "deadline", appealDeadline == null ? "" : appealDeadline.toString()));
            m.put("updatedAt", updatedAt == null ? null : updatedAt.toString());
            return m;
        }
    }

    private final WorkflowProperties props;
    private final WorkflowStore store;
    private final MediaHoldService holds;
    private final MediaAssetRepository assets;
    private final MediaProperties mediaProps;
    private final MeterRegistry meters;
    private final TransactionTemplate requiresNew;

    public ModerationWorkflowService(WorkflowProperties props, WorkflowStore store, MediaHoldService holds, MediaAssetRepository assets,
                                     MediaProperties mediaProps, MeterRegistry meters, PlatformTransactionManager tm) {
        this.props = props; this.store = store; this.holds = holds; this.assets = assets; this.mediaProps = mediaProps; this.meters = meters;
        this.requiresNew = new TransactionTemplate(tm);
        this.requiresNew.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    /** BUCKET-mode CDN support: seals an unapproved asset's public objects under quarantine/ (optional — absent in hand-built tests). */
    private QuarantineVault vault;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void attachVault(QuarantineVault vault) { this.vault = vault; }

    @PostConstruct
    void validate() {
        boolean bucket = "BUCKET".equalsIgnoreCase(mediaProps.getServing().getCdnMode())
                && mediaProps.getServing().getCdnBase() != null && !mediaProps.getServing().getCdnBase().isBlank();
        // A bucket-fronting CDN is only acceptable when the vault can move objects out of its reach.
        props.validate(bucket && (vault == null || !vault.supported()));
        if (props.getMode().active()) {
            log.warn("[MOD-WF] quarantine workflow mode={} (grandfather-before={}, malware={})", props.getMode(),
                    props.getGrandfatherBefore(), props.getMalware().isEnabled() ? "clamd" : "disabled");
        }
    }

    public boolean active() { return props.getMode().active(); }

    // ── step 01 / 02: intake ─────────────────────────────────────────────

    /**
     * An asset now exists (the file is stored, its URL not yet handed out): put it in quarantine and queue its scan.
     * One transaction writes the PENDING_SCAN row, the job, the outbox event and the audit row — so no crash can leave an
     * asset half-enrolled. Never throws: in ENFORCE an asset without a row is already private (fail closed) and the
     * sweeper enrols it; failing the user's upload would add nothing.
     *
     * @return true when this call enrolled the asset
     */
    public boolean intake(UUID assetId, UUID ownerId, MediaSurface surface, MediaKind kind, Double firstScore) {
        if (!props.getMode().active() || assetId == null) return false;
        String key = surface == null ? "post-media" : surface.configKey();
        if (!props.covers(key)) return false;
        try {
            Boolean enrolled = requiresNew.execute(st -> enrolInTx(assetId, ownerId, key, kind == null ? MediaKind.FILE : kind, firstScore));
            if (Boolean.TRUE.equals(enrolled) && vault != null) vault.seal(assetId);   // BUCKET-mode CDN: out of the CDN's reach at once
            return Boolean.TRUE.equals(enrolled);
        } catch (Exception e) {
            meters.counter("moderation.workflow.intake_failed", "surface", key).increment();
            log.error("[MOD-WF] could not enrol asset {} ({}): {} — private until the sweeper enrols it", assetId, key, e.getMessage());
            return false;
        }
    }

    /** The transactional core; package-visible so tests can drive it inside their own rolled-back transaction. */
    boolean enrolInTx(UUID assetId, UUID ownerId, String surfaceKey, MediaKind kind, Double firstScore) {
        boolean enforcing = props.getMode().enforcing();
        if (!store.enrol(assetId, ownerId, surfaceKey, kind.name(), enforcing, firstScore, "WF_" + props.getMode().name())) return false;
        store.ensureJob(assetId, 1, kind.name());
        store.enqueue(assetId, WorkflowScanMessage.EVENT_SCAN, new WorkflowScanMessage(assetId, 1, false), null);
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("mode", props.getMode().name());
        detail.put("surface", surfaceKey);
        detail.put("kind", kind.name());
        store.action(assetId, "SYSTEM", "workflow", null, "INTAKE", null, WorkflowStatus.PENDING_SCAN.name(),
                "upload registered; private until approved", null, null, null, detail);
        holds.invalidate(assetId);
        meters.counter("moderation.workflow.intake", "surface", surfaceKey, "kind", kind.name(), "mode", props.getMode().name()).increment();
        return true;
    }

    // ── status ───────────────────────────────────────────────────────────

    /** The owner of an asset, whether or not the workflow knows it. */
    public Optional<UUID> ownerOf(UUID assetId) {
        Optional<WRow> row = store.find(assetId);
        if (row.isPresent() && row.get().ownerId() != null) return Optional.of(row.get().ownerId());
        return assets.findById(assetId).map(MediaAsset::getOwnerId);
    }

    public StatusView status(UUID assetId) {
        WRow row = store.find(assetId).orElse(null);
        if (row == null) {
            MediaAsset a = assets.findById(assetId).orElseThrow(() -> new ResourceNotFoundException("Media", "id", assetId));
            boolean legacy = !WorkflowStore.isNewerThan(a.getCreatedAt(), props.getGrandfatherBefore());
            // Never enrolled: legacy files are public as they always were; a new one in ENFORCE is private and about to be enrolled.
            boolean pending = props.getMode().enforcing() && !legacy;
            return new StatusView(assetId, pending ? WorkflowStatus.PENDING_SCAN : WorkflowStatus.APPROVED,
                    pending ? "PROCESSING" : "APPROVED", !pending, "NONE", false, null,
                    a.getCreatedAt() == null ? null : a.getCreatedAt().atZone(ZoneId.systemDefault()).toOffsetDateTime(), false);
        }
        WorkflowStatus st = row.status();
        boolean pub = !props.getMode().enforcing() || !row.workflow() && !isHeldLegacy(row) || st == WorkflowStatus.APPROVED;
        OffsetDateTime deadline = st == WorkflowStatus.REJECTED && row.decidedAt() != null ? row.decidedAt().plusDays(props.getAppeal().getWindowDays()) : null;
        boolean canAppeal = row.workflow() && st == WorkflowStatus.REJECTED && "NONE".equals(row.appealStatus())
                && deadline != null && deadline.isAfter(OffsetDateTime.now());
        return new StatusView(assetId, st, reasonOf(row), pub, row.appealStatus(), canAppeal, deadline, row.updatedAt(), row.workflow());
    }

    private static boolean isHeldLegacy(WRow row) { return "HELD".equals(row.state()) || "REJECTED".equals(row.state()); }

    private static String reasonOf(WRow row) {
        if (row.publicReason() != null) return row.publicReason();
        return switch (row.status()) {
            case APPROVED -> "APPROVED";
            case REVIEW -> "UNDER_REVIEW";
            case REJECTED -> "POLICY_VIOLATION";
            case SCAN_FAILED -> "SCAN_UNAVAILABLE";
            default -> "PROCESSING";
        };
    }

    // ── appeals ──────────────────────────────────────────────────────────

    /** The owner contests a rejection. One appeal per decision, inside the window. */
    public StatusView openAppeal(UUID ownerId, UUID assetId, String text) {
        WRow row = store.find(assetId).filter(WRow::workflow).orElseThrow(() -> new ResourceNotFoundException("Media", "id", assetId));
        if (!ownerId.equals(row.ownerId())) throw new ForbiddenException("This media does not belong to you.", "NOT_MEDIA_OWNER");
        String clean = text == null ? "" : text.trim();
        if (clean.length() < 5) throw new BadRequestException("Please tell us briefly why this should be reviewed again.", "APPEAL_TEXT_REQUIRED");
        if (clean.length() > props.getAppeal().getMaxTextLength()) clean = clean.substring(0, props.getAppeal().getMaxTextLength());
        if (row.status() != WorkflowStatus.REJECTED) throw new BadRequestException("Only a restricted file can be appealed.", "APPEAL_NOT_ALLOWED");
        if (!"NONE".equals(row.appealStatus())) throw new BadRequestException("This decision was already appealed.", "APPEAL_ALREADY_OPEN");
        String text2 = clean;
        Integer changed = requiresNew.execute(st -> {
            int n = store.openAppeal(assetId, ownerId, text2, props.getAppeal().getWindowDays());
            if (n > 0) store.action(assetId, "OWNER", "owner", ownerId, "APPEAL_OPENED", row.status().name(), row.status().name(),
                    "owner appeal", null, row.fusionVersion(), null, Map.of("length", text2.length()));
            return n;
        });
        if (changed == null || changed == 0) throw new BadRequestException("The appeal window for this file has closed.", "APPEAL_WINDOW_CLOSED");
        meters.counter("moderation.workflow.appeal", "event", "opened").increment();
        return status(assetId);
    }

    // ── backfill / self-heal ─────────────────────────────────────────────

    public record BackfillResult(int grandfathered, int enrolled) {}

    /**
     * Idempotent. (1) Legacy assets (created before the cutoff) get an APPROVED row so status, stats and the admin list
     * treat every asset uniformly — they were public before and stay public. (2) Assets at or after the cutoff that the
     * workflow never saw are enrolled (they are private meanwhile, in ENFORCE).
     */
    public BackfillResult backfill(int limit) {
        if (props.getGrandfatherBefore() == null) throw new BadRequestException("Set nibras.moderation.workflow.grandfather-before first.", "GRANDFATHER_CUTOFF_MISSING");
        LocalDateTime cutoff = LocalDateTime.ofInstant(props.getGrandfatherBefore(), ZoneId.systemDefault());
        int g = store.grandfather(cutoff, Math.max(1, limit));
        int e = enrolOrphans(limit);
        return new BackfillResult(g, e);
    }

    /** Assets created at or after the cutoff with no workflow row at all — enrol them. */
    public int enrolOrphans(int limit) {
        if (!props.getMode().active() || props.getGrandfatherBefore() == null) return 0;
        LocalDateTime cutoff = LocalDateTime.ofInstant(props.getGrandfatherBefore(), ZoneId.systemDefault());
        int n = 0;
        for (UUID id : store.assetsWithoutRow(cutoff, Math.max(1, limit))) {
            MediaAsset a = assets.findById(id).orElse(null);
            if (a == null || a.getType() == null) continue;
            MediaKind kind = switch (a.getType()) {
                case IMAGE -> MediaKind.IMAGE;
                case AUDIO -> MediaKind.AUDIO;
                case DOCUMENT -> MediaKind.FILE;
                default -> MediaKind.VIDEO;
            };
            if (intake(id, a.getOwnerId(), MediaSurface.POST_MEDIA, kind, null)) n++;
        }
        return n;
    }
}
