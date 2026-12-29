package ak.dev.nibras.app.create.job;

import ak.dev.nibras.app.common.cache.RateLimiter;
import ak.dev.nibras.app.common.exception.AppException;
import ak.dev.nibras.app.common.exception.BadRequestException;
import ak.dev.nibras.app.create.CreateAnalytics;
import ak.dev.nibras.app.create.CreateProperties;
import ak.dev.nibras.app.create.draft.DraftStore;
import ak.dev.nibras.app.create.job.PublishJobDtos.*;
import ak.dev.nibras.app.create.job.PublishJobModel.ItemRow;
import ak.dev.nibras.app.create.job.PublishJobModel.JobRow;
import ak.dev.nibras.app.create.job.PublishJobModel.Observation;
import ak.dev.nibras.app.create.job.PublishTargets.TargetState;
import ak.dev.nibras.app.create.layout.LayoutService;
import ak.dev.nibras.app.media.entity.MediaAsset;
import ak.dev.nibras.app.media.repository.MediaAssetRepository;
import ak.dev.nibras.app.media.service.MediaAssetService;
import ak.dev.nibras.app.media.service.UploadSessionService;
import ak.dev.nibras.app.post.cassandra.service.CassandraPostService;
import ak.dev.nibras.app.post.cassandra.service.CassandraStoryService;
import ak.dev.nibras.app.post.dto.PostLayoutDto;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.DoubleSupplier;

/**
 * Publish jobs (spec Part C, docs/create/CREATE_FLOW.md section 2).
 *
 * <ul>
 *   <li><b>One source of truth.</b> The job row is the truth; the client mirrors it in a local queue. Percentages are computed
 *       from what the server really knows ({@link ProgressMath}).</li>
 *   <li><b>Only legal transitions</b> ({@link JobState#ALLOWED}); anything else is refused with {@code 409 ILLEGAL_TRANSITION}
 *       and logged.</li>
 *   <li><b>Fail closed.</b> The target is created through the existing services, so a post that is not approved stays hidden and
 *       the job waits in MODERATION_PENDING. A job that fails never leaves something public.</li>
 *   <li><b>Idempotent.</b> {@code (user, Idempotency-Key)} is unique: the same key returns the same job.</li>
 *   <li><b>Exactly-once advance.</b> The sweeper takes a row lock with SKIP LOCKED; user actions take the same lock.</li>
 * </ul>
 */
@Slf4j
@Service
public class PublishJobService {

    /** Failures that retrying cannot fix: the file itself is the problem. */
    static final Set<String> FINAL_CODES = Set.of("VIDEO_TOO_LARGE", "UNSUPPORTED_FORMAT", "CORRUPT_FILE", "MEDIA_NOT_FOUND");
    /** Failures the user can simply retry. */
    static final Set<String> RETRYABLE_CODES = Set.of("NETWORK_LOST", "SERVER_BUSY", "UPLOAD_FAILED", "COMPRESSION_FAILED",
            "PROCESSING_FAILED", "TARGET_CREATE_FAILED");
    private static final Set<String> CLIENT_FAIL_CODES = Set.of("NETWORK_LOST", "VIDEO_TOO_LARGE", "UNSUPPORTED_FORMAT", "SERVER_BUSY",
            "UPLOAD_FAILED", "COMPRESSION_FAILED", "CORRUPT_FILE");

    private final PublishJobStore store;
    private final CreateProperties props;
    private final ItemObserver observer;
    private final PublishTargets targets;
    private final LayoutService layouts;
    private final MediaAssetRepository assets;
    private final ObjectMapper json;
    private final ProgressCache progress;
    private final PublishJobEvents events;
    private final RateLimiter rateLimiter;
    private final MeterRegistry meters;
    private final CreateAnalytics analytics;
    private final TransactionTemplate tx;
    private final ObjectProvider<DraftStore> drafts;
    private final ObjectProvider<UploadSessionService> uploadSessions;
    private final ObjectProvider<MediaAssetService> mediaAssets;
    private final ObjectProvider<CassandraPostService> posts;
    private final ObjectProvider<CassandraStoryService> stories;

    private final java.util.concurrent.Executor executor;
    private DoubleSupplier random = Math::random;

    public PublishJobService(PublishJobStore store, CreateProperties props, ItemObserver observer, PublishTargets targets,
                             LayoutService layouts, MediaAssetRepository assets, ObjectMapper json, ProgressCache progress,
                             PublishJobEvents events, RateLimiter rateLimiter, MeterRegistry meters, CreateAnalytics analytics,
                             PlatformTransactionManager txManager, ObjectProvider<DraftStore> drafts,
                             ObjectProvider<UploadSessionService> uploadSessions, ObjectProvider<MediaAssetService> mediaAssets,
                             ObjectProvider<CassandraPostService> posts, ObjectProvider<CassandraStoryService> stories,
                             org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor taskExecutor) {
        this.store = store; this.props = props; this.observer = observer; this.targets = targets; this.layouts = layouts;
        this.assets = assets; this.json = json; this.progress = progress; this.events = events; this.rateLimiter = rateLimiter;
        this.meters = meters; this.analytics = analytics; this.tx = new TransactionTemplate(txManager); this.drafts = drafts;
        this.uploadSessions = uploadSessions; this.mediaAssets = mediaAssets; this.posts = posts; this.stories = stories;
        this.executor = taskExecutor;
    }

    /** For tests: a deterministic jitter source. */
    void setRandom(DoubleSupplier random) { this.random = random; }

    // ══════════════════════════════════════════════════════════════════════════
    //  create
    // ══════════════════════════════════════════════════════════════════════════

    @Transactional
    public CreateResult create(UUID userId, String idempotencyKey, CreateJobRequest req) {
        requireEnabled();
        String key = validKey(idempotencyKey);
        Optional<JobRow> existing = store.findByKey(userId, key);
        if (existing.isPresent()) return new CreateResult(view(existing.get(), store.items(existing.get().id())), false);

        rateLimiter.check("publish-job", userId, props.getLimits().getCreatesPerMinute(), Duration.ofMinutes(1));
        if (req == null || req.kind() == null) throw new BadRequestException("A job needs a kind.", "INVALID_KIND");
        String kind = req.kind().trim().toUpperCase(Locale.ROOT);
        if (!PublishJobModel.KINDS.contains(kind)) throw new BadRequestException("Unknown kind " + req.kind() + ".", "INVALID_KIND");
        if (store.countActive(userId, kind) >= props.getLimits().getMaxActiveJobsPerKind()) {
            throw new AppException("You have too many unfinished uploads of this kind.", HttpStatus.TOO_MANY_REQUESTS, "TOO_MANY_ACTIVE_JOBS");
        }

        List<ItemSpec> specs = req.items() == null ? List.of() : req.items();
        validateShape(kind, req, specs);
        PostLayoutDto layout = resolveLayout(kind, specs, req.layout());

        UUID id = UUID.randomUUID();
        Instant now = Instant.now();
        boolean autoStart = req.autoStart() == null || req.autoStart();
        JobRow row = new JobRow(id, userId, kind, autoStart ? JobState.PREPARING : JobState.DRAFT, null, key, 0, 0, null, null, null,
                null, null, kind, null, 0, null, layoutJson(layout, req.layout()), payloadJson(req), req.draftId(), 0, now, now, null);
        if (!store.insertJob(row)) {
            // lost a race with the same key from the same user: that job wins
            JobRow winner = store.findByKey(userId, key).orElseThrow();
            return new CreateResult(view(winner, store.items(winner.id())), false);
        }
        List<ItemRow> items = new ArrayList<>();
        for (int i = 0; i < specs.size(); i++) {
            ItemRow it = itemOf(id, i, specs.get(i));
            store.insertItem(it);
            items.add(it);
            // an asset id given at creation attaches the upload right away
            if (specs.get(i).mediaId() != null) items.set(i, attachNow(userId, id, items.get(i), specs.get(i).mediaId()));
        }
        count("create.job.created", "kind", kind);
        analytics.recordMap("publish_job_created", Map.of("kind", kind, "items", specs.size()));
        JobRow created = store.find(id).orElseThrow();
        emit(created);
        // text-only jobs have nothing to upload: an async push (right after commit) takes them straight through; the sweeper is the net
        if (autoStart && specs.isEmpty()) kickAfterCommit(id);
        return new CreateResult(view(created, store.items(id)), true);
    }

    private ItemRow attachNow(UUID userId, UUID jobId, ItemRow item, UUID mediaId) {
        MediaAsset a = assets.findById(mediaId).orElse(null);
        if (a == null || !userId.equals(a.getOwnerId())) throw new AppException("That media is not yours.", HttpStatus.NOT_FOUND, "MEDIA_NOT_FOUND");
        ItemRow next = new ItemRow(item.id(), item.jobId(), item.position(), item.mediaKind(), item.bytesTotal(), item.bytesConfirmed(),
                PublishJobModel.I_UPLOADING, item.uploadId(), mediaId, item.imageId(), item.uploadSessionId(), item.contentHash(), item.width(),
                item.height(), item.durationMs(), item.fitMode(), item.focalX(), item.focalY(), item.altText(), item.compressPct(), null);
        store.updateItem(next);
        return next;
    }

    // ══════════════════════════════════════════════════════════════════════════
    //  read
    // ══════════════════════════════════════════════════════════════════════════

    public JobView get(UUID userId, UUID id) {
        requireEnabled();
        JobRow job = owned(userId, id);
        return view(job, store.items(id));
    }

    /** For the event stream: null when the job is gone or not the caller's. */
    public JobView viewForStream(UUID userId, UUID id) {
        return store.findOwned(id, userId).map(j -> view(j, store.items(id))).orElse(null);
    }

    public JobPage list(UUID userId, List<String> states, String kind, boolean activeOnly, String cursor, int limit) {
        requireEnabled();
        int n = Math.max(1, Math.min(50, limit));
        Instant before = null;
        if (cursor != null && !cursor.isBlank()) {
            try { before = Instant.parse(cursor); } catch (Exception e) { throw new BadRequestException("Invalid cursor.", "INVALID_CURSOR"); }
        }
        List<JobState> parsed = new ArrayList<>();
        if (states != null) {
            for (String s : states) {
                for (String part : s.split(",")) {
                    if (part.isBlank()) continue;
                    try { parsed.add(JobState.valueOf(part.trim().toUpperCase(Locale.ROOT))); }
                    catch (IllegalArgumentException e) { throw new BadRequestException("Unknown state " + part + ".", "INVALID_ITEMS"); }
                }
            }
        }
        String k = kind == null || kind.isBlank() ? null : kind.trim().toUpperCase(Locale.ROOT);
        List<JobRow> rows = store.list(userId, parsed, k, activeOnly, before, n + 1);
        boolean more = rows.size() > n;
        List<JobRow> page = more ? rows.subList(0, n) : rows;
        List<JobView> views = new ArrayList<>();
        for (JobRow r : page) views.add(view(r, store.items(r.id())));
        return new JobPage(views, more ? page.get(page.size() - 1).createdAt().toString() : null);
    }

    // ══════════════════════════════════════════════════════════════════════════
    //  user actions
    // ══════════════════════════════════════════════════════════════════════════

    @Transactional
    public JobView start(UUID userId, UUID id) {
        requireEnabled();
        JobRow job = lockOwned(userId, id);
        if (job.state() == JobState.PREPARING) return view(job, store.items(id));
        W w = W.of(job);
        move(w, JobState.PREPARING);
        return save(w);
    }

    @Transactional
    public JobView attach(UUID userId, UUID id, int position, AttachRequest req) {
        requireEnabled();
        JobRow job = lockOwned(userId, id);
        if (job.state().terminal() || job.state() == JobState.REJECTED || job.state() == JobState.FAILED_FINAL || job.state() == JobState.CANCELLED) {
            throw illegal(job.state(), "attach");
        }
        ItemRow item = store.item(id, position).orElseThrow(() -> new BadRequestException("This job has no item " + position + ".", "INVALID_ITEMS"));
        if (req == null) throw new BadRequestException("Say which upload this item is.", "INVALID_ITEMS");
        int given = (req.mediaId() != null ? 1 : 0) + (req.imageId() != null ? 1 : 0) + (req.uploadSessionId() != null ? 1 : 0);
        if (given != 1) throw new BadRequestException("Give exactly one of mediaId, imageId or uploadSessionId.", "INVALID_ITEMS");

        UUID asset = req.mediaId() != null ? req.mediaId() : req.imageId();
        UUID current = item.assetId();
        if (asset != null && current != null && !asset.equals(current) && job.state() != JobState.FAILED_RETRYABLE) {
            throw new AppException("This item already has an upload.", HttpStatus.CONFLICT, "ITEM_ALREADY_ATTACHED");
        }
        if (asset != null) {
            MediaAsset a = assets.findById(asset).orElse(null);
            if (a == null || !userId.equals(a.getOwnerId())) throw new AppException("That media is not yours.", HttpStatus.NOT_FOUND, "MEDIA_NOT_FOUND");
        }
        if (req.uploadSessionId() != null) {
            UploadSessionService svc = uploadSessions.getIfAvailable();
            if (svc != null) svc.status(userId, req.uploadSessionId());      // 404 unless it is the caller's open session
        }
        long total = req.bytesTotal() != null && req.bytesTotal() > 0 ? req.bytesTotal() : (item.bytesTotal() == null ? 0 : item.bytesTotal());
        ItemRow next = new ItemRow(item.id(), item.jobId(), item.position(), item.mediaKind(), total > 0 ? total : null,
                asset != null && !asset.equals(current) ? 0 : item.bytesConfirmed(),
                PublishJobModel.I_UPLOADING, item.uploadId(),
                req.mediaId() != null ? req.mediaId() : item.mediaId(), req.imageId() != null ? req.imageId() : item.imageId(),
                req.uploadSessionId() != null ? req.uploadSessionId() : item.uploadSessionId(),
                req.contentHash() != null ? req.contentHash() : item.contentHash(),
                positive(req.width(), item.width()), positive(req.height(), item.height()), item.durationMs(), item.fitMode(), item.focalX(),
                item.focalY(), item.altText(), item.compressPct(), null);
        store.updateItem(next);

        W w = W.of(job);
        // uploading has started: a job still preparing or compressing moves on (the client may also say so itself)
        if (w.state == JobState.PREPARING || w.state == JobState.COMPRESSING) move(w, JobState.UPLOADING);
        advanceInPlace(w);
        return save(w);
    }

    @Transactional
    public JobView phase(UUID userId, UUID id, PhaseRequest req) {
        requireEnabled();
        JobRow job = lockOwned(userId, id);
        if (req == null) throw new BadRequestException("Send a phase or a failCode.", "INVALID_ITEMS");
        W w = W.of(job);
        if (req.failCode() != null && !req.failCode().isBlank()) {
            String code = req.failCode().trim().toUpperCase(Locale.ROOT);
            if (!CLIENT_FAIL_CODES.contains(code)) throw new BadRequestException("Unknown failCode " + code + ".", "INVALID_ITEMS");
            if (job.state().terminal() || job.state() == JobState.REJECTED || job.state() == JobState.FAILED_FINAL) throw illegal(job.state(), "fail");
            if (req.itemPosition() != null) {
                store.item(id, req.itemPosition()).ifPresent(i -> store.updateItem(withState(i, PublishJobModel.I_FAILED, code)));
            }
            fail(w, code);
            return save(w);
        }
        JobState to = parsePhase(req.phase());
        if (req.progressPct() != null) {
            int pct = Math.max(0, Math.min(100, req.progressPct()));
            for (ItemRow i : store.items(id)) {
                if (req.itemPosition() != null && i.position() != req.itemPosition()) continue;
                if (req.itemPosition() == null && !i.video()) continue;
                if (pct > i.compressPct()) store.updateItem(withCompress(i, pct));
            }
            w.phasePct = Math.max(w.phasePct, pct);
        }
        if (w.state != to) {
            if (w.state == JobState.PAUSED || w.state == JobState.FAILED_RETRYABLE) throw illegal(w.state, "phase");
            move(w, to);
        }
        return save(w);
    }

    @Transactional
    public JobView pause(UUID userId, UUID id, String reason) {
        requireEnabled();
        JobRow job = lockOwned(userId, id);
        String r = reason == null || reason.isBlank() ? "USER" : reason.trim().toUpperCase(Locale.ROOT);
        if (!Set.of("USER", "WAITING_FOR_NETWORK", "WIFI_ONLY").contains(r)) throw new BadRequestException("Unknown pause reason " + reason + ".", "INVALID_ITEMS");
        if (job.state() == JobState.PAUSED) return view(job, store.items(id));      // already paused: idempotent
        W w = W.of(job);
        JobState from = w.state;
        move(w, JobState.PAUSED);
        w.resumeState = from;
        w.pausedReason = r;
        return save(w);
    }

    @Transactional
    public JobView resume(UUID userId, UUID id) {
        requireEnabled();
        JobRow job = lockOwned(userId, id);
        if (job.state() != JobState.PAUSED) {
            if (job.state().active() && job.state() != JobState.DRAFT) return view(job, store.items(id));    // already running
            throw illegal(job.state(), "resume");
        }
        W w = W.of(job);
        JobState into = w.resumeState != null && w.resumeState.canMoveTo(JobState.PAUSED) ? w.resumeState : JobState.UPLOADING;
        move(w, into);
        w.resumeState = null;
        w.pausedReason = null;
        return save(w);
    }

    @Transactional
    public JobView cancel(UUID userId, UUID id) {
        requireEnabled();
        JobRow job = lockOwned(userId, id);
        if (job.state() == JobState.CANCELLED) return view(job, store.items(id));         // idempotent
        W w = W.of(job);
        JobState from = w.state;
        move(w, JobState.CANCELLED);
        w.finishedAt = Instant.now();
        // stop the transfers and take the unfinished target back: nothing half-made stays visible
        for (ItemRow i : store.items(id)) {
            if (i.uploadSessionId() != null && i.assetId() == null) {
                UploadSessionService svc = uploadSessions.getIfAvailable();
                try { if (svc != null) svc.cancel(userId, i.uploadSessionId()); } catch (RuntimeException e) { log.debug("[CREATE] session cancel skipped: {}", e.getMessage()); }
            }
        }
        if (w.targetId != null && (from == JobState.PROCESSING || from == JobState.MODERATION_PENDING)) removeTarget(w);
        count("create.job.cancelled", "from", from.name());
        return save(w);
    }

    @Transactional
    public JobView retry(UUID userId, UUID id) {
        requireEnabled();
        JobRow job = lockOwned(userId, id);
        if (job.state() != JobState.FAILED_RETRYABLE) throw illegal(job.state(), "retry");
        W w = W.of(job);
        int manual = payloadInt(w.payload, "manualRetries") + 1;
        if (manual > props.getRetry().getMaxAttempts()) {
            w.payload.put("manualRetries", manual);
            move(w, JobState.FAILED_FINAL);
            w.failCode = "RETRIES_EXHAUSTED";
            w.failHint = null;
            w.finishedAt = Instant.now();
            count("create.job.failed", "code", "RETRIES_EXHAUSTED");
            return save(w);
        }
        w.payload.put("manualRetries", manual);
        List<ItemRow> items = store.items(id);
        boolean allAttached = !items.isEmpty() && items.stream().allMatch(i -> i.assetId() != null && !PublishJobModel.I_FAILED.equals(i.state()));
        boolean hasTarget = w.targetId != null;
        JobState into = items.isEmpty() || allAttached || hasTarget ? JobState.PROCESSING : JobState.UPLOADING;
        if (!w.state.canMoveTo(into)) into = JobState.UPLOADING;
        for (ItemRow i : items) {
            if (PublishJobModel.I_FAILED.equals(i.state()) || i.failCode() != null) {
                store.updateItem(withState(i, i.assetId() == null ? PublishJobModel.I_PENDING : PublishJobModel.I_UPLOADING, null));
            }
        }
        move(w, into);
        w.failCode = null; w.failHint = null; w.attempts = 0; w.nextAttemptAt = null; w.finishedAt = null;
        return save(w);
    }

    // ══════════════════════════════════════════════════════════════════════════
    //  server-driven advance (sweeper, async push)
    // ══════════════════════════════════════════════════════════════════════════

    /** One job, one transaction, one row lock (SKIP LOCKED: a job another worker holds is left to it). */
    public void advanceById(UUID id) {
        try {
            tx.executeWithoutResult(status -> {
                JobRow job = store.lockForAdvance(id).orElse(null);
                if (job == null) return;
                W w = W.of(job);
                advanceInPlace(w);
                if (w.dirty || w.changedState) save(w);
            });
        } catch (RuntimeException e) {
            log.warn("[CREATE] advance of job {} failed: {}", id, e.toString());
        }
    }

    /**
     * Looks at the real pipelines and moves the job as far as the evidence allows, accumulating the changes in {@code w}; the
     * caller saves. The row must be locked.
     */
    void advanceInPlace(W w) {
        int guard = 0;
        while (guard++ < 4) {                 // a zero-item job passes through several states in one go
            JobState before = w.state;
            switch (w.state) {
                case PREPARING -> {
                    if (store.items(w.id).isEmpty()) move(w, JobState.UPLOADING);
                }
                case UPLOADING -> advanceUploading(w);
                case PROCESSING -> advanceProcessing(w);
                case MODERATION_PENDING -> advanceModeration(w);
                default -> { /* client-driven or settled */ }
            }
            if (w.state == before) break;
        }
    }

    private void advanceUploading(W w) {
        if ("CHAT_ATTACHMENT".equals(w.kind)) { advanceChat(w); return; }
        List<ItemRow> items = refresh(w);
        if (resolveItemFailures(w, items)) return;
        boolean allAttached = items.stream().allMatch(i -> i.assetId() != null
                && (PublishJobModel.I_UPLOADED.equals(i.state()) || PublishJobModel.I_PROCESSING.equals(i.state()) || PublishJobModel.I_READY.equals(i.state())));
        if (allAttached) { move(w, JobState.PROCESSING); return; }
        // nothing heard for too long: let the user retry rather than leave it spinning
        Instant idleSince = w.updatedAt == null ? w.createdAt : w.updatedAt;
        if (idleSince != null && Duration.between(idleSince, Instant.now()).toMinutes() >= props.getSweeper().getIdleUploadMinutes()) {
            fail(w, "NETWORK_LOST");
        }
    }

    private void advanceProcessing(W w) {
        if (w.targetId != null) { evaluateTarget(w); return; }
        List<ItemRow> items = refresh(w);
        if (resolveItemFailures(w, items)) return;
        boolean allReady = items.stream().allMatch(i -> PublishJobModel.I_READY.equals(i.state()));
        if (!allReady) return;
        if (w.nextAttemptAt != null && w.nextAttemptAt.isAfter(Instant.now())) return;      // backing off
        PublishTargets.Created created;
        try {
            created = targets.create(w.snapshot(), items);
        } catch (BadRequestException e) {
            if ("MEDIA_NOT_READY".equals(e.getErrorCode())) return;                       // the pipelines catch up
            permanentOrRetry(w, e);
            return;
        } catch (AppException e) {
            permanentOrRetry(w, e);
            return;
        } catch (RuntimeException e) {
            transientFailure(w, e);
            return;
        }
        w.targetId = created.id();
        w.targetKind = created.kind();
        w.attempts = 0;
        w.nextAttemptAt = null;
        applyTargetState(w, created.state());
    }

    private void advanceModeration(W w) {
        if (w.targetId == null) { move(w, JobState.PROCESSING); return; }
        evaluateTarget(w);
    }

    private void advanceChat(W w) {
        PublishTargets.Created created;
        try {
            created = w.targetId != null ? new PublishTargets.Created("CHAT_ATTACHMENT", w.targetId, targets.state(w.snapshot()))
                                         : targets.create(w.snapshot(), List.of());
        } catch (AppException e) {
            permanentOrRetry(w, e);
            return;
        }
        w.targetId = created.id();
        w.targetKind = "CHAT_ATTACHMENT";
        switch (created.state()) {
            case PUBLISHED -> { move(w, JobState.PROCESSING); applyTargetState(w, TargetState.PUBLISHED); }
            case REJECTED -> { move(w, JobState.PROCESSING); applyTargetState(w, TargetState.REJECTED); }
            case GONE -> { move(w, JobState.CANCELLED); w.finishedAt = Instant.now(); }
            default -> { /* still uploading or processing on the chat side */ }
        }
    }

    private void evaluateTarget(W w) {
        applyTargetState(w, targets.state(w.snapshot()));
    }

    private void applyTargetState(W w, TargetState state) {
        switch (state) {
            case PUBLISHED -> {
                if (w.state == JobState.UPLOADING) move(w, JobState.PROCESSING);
                move(w, JobState.PUBLISHED);
                w.finishedAt = Instant.now();
                w.failCode = null; w.failHint = null;
                count("create.job.published", "kind", w.kind);
                DraftStore d = drafts.getIfAvailable();
                if (d != null && w.draftId != null) { try { d.delete(w.userId, w.draftId); } catch (RuntimeException ignored) { /* the job is done */ } }
            }
            case PENDING_REVIEW -> { if (w.state != JobState.MODERATION_PENDING) move(w, JobState.MODERATION_PENDING); }
            case REJECTED -> {
                if (w.state == JobState.UPLOADING) move(w, JobState.PROCESSING);
                move(w, JobState.REJECTED);
                w.reasonCode = "MODERATION_NOT_APPROVED";       // neutral: no scores, no detail
                w.finishedAt = Instant.now();
                if ("AVATAR".equals(w.kind) || "COVER".equals(w.kind)) removeTarget(w);     // a refused image does not stay on the profile
                count("create.job.rejected", "kind", w.kind);
            }
            case GONE -> {
                if (w.state.canMoveTo(JobState.CANCELLED)) move(w, JobState.CANCELLED);
                w.finishedAt = Instant.now();
            }
        }
    }

    /** Applies each item's observation; returns true when the job itself changed state because of a failed or rejected item. */
    private boolean resolveItemFailures(W w, List<ItemRow> items) {
        for (ItemRow i : items) {
            if (PublishJobModel.I_REJECTED.equals(i.state())) {
                move(w, w.state == JobState.UPLOADING ? JobState.PROCESSING : w.state);
                if (w.state.canMoveTo(JobState.REJECTED)) move(w, JobState.REJECTED);
                w.reasonCode = "MODERATION_NOT_APPROVED";
                w.finishedAt = Instant.now();
                return true;
            }
        }
        for (ItemRow i : items) {
            if (PublishJobModel.I_FAILED.equals(i.state())) {
                fail(w, i.failCode() == null ? "PROCESSING_FAILED" : i.failCode());
                return true;
            }
        }
        return false;
    }

    /** Re-reads every item from the pipelines and stores what changed. */
    private List<ItemRow> refresh(W w) {
        List<ItemRow> out = new ArrayList<>();
        for (ItemRow i : store.items(w.id)) {
            Observation o = observer.observe(w.userId, i);
            ItemRow n = applyObservation(i, o);
            if (!n.equals(i)) { store.updateItem(n); w.dirty = true; }
            out.add(n);
        }
        return out;
    }

    static ItemRow applyObservation(ItemRow i, Observation o) {
        String state = o.state();
        if (PublishJobModel.I_UPLOADING.equals(state) && !PublishJobModel.I_PENDING.equals(i.state())
                && Set.of(PublishJobModel.I_UPLOADED, PublishJobModel.I_PROCESSING, PublishJobModel.I_READY).contains(i.state()) && i.assetId() != null) {
            state = i.state();       // never fall back from a later state (the pipelines only move forward)
        }
        long confirmed = o.bytesConfirmed() == null ? i.bytesConfirmed() : Math.max(i.bytesConfirmed(), o.bytesConfirmed());
        Long total = i.bytesTotal() != null && i.bytesTotal() > 0 ? i.bytesTotal() : o.bytesTotal();
        if (total != null && confirmed > total) confirmed = total;
        return new ItemRow(i.id(), i.jobId(), i.position(), i.mediaKind(), total, confirmed, state, i.uploadId(), i.mediaId(), i.imageId(),
                i.uploadSessionId(), i.contentHash(), o.width() != null ? o.width() : i.width(), o.height() != null ? o.height() : i.height(),
                o.durationMs() != null ? o.durationMs() : i.durationMs(), i.fitMode(), i.focalX(), i.focalY(), i.altText(), i.compressPct(),
                PublishJobModel.I_FAILED.equals(state) || PublishJobModel.I_REJECTED.equals(state) ? o.failCode() : null);
    }

    // ── failure handling ──────────────────────────────────────────────────────

    private void fail(W w, String code) {
        boolean retryable = RETRYABLE_CODES.contains(code) && !FINAL_CODES.contains(code);
        JobState to = retryable ? JobState.FAILED_RETRYABLE : JobState.FAILED_FINAL;
        if (w.state == to) return;
        if (!w.state.canMoveTo(to)) {
            // e.g. MODERATION_PENDING cannot fail finally; retryable is the legal exit
            to = w.state.canMoveTo(JobState.FAILED_RETRYABLE) ? JobState.FAILED_RETRYABLE : to;
        }
        JobState from = w.state;
        move(w, to);
        w.phase = from.name();
        w.failCode = code;
        w.failHint = hintFor(code);
        if (to == JobState.FAILED_FINAL) w.finishedAt = Instant.now();
        count("create.job.failed", "code", code);
        analytics.recordMap("publish_job_failed", Map.of("code", code));
    }

    private void permanentOrRetry(W w, AppException e) {
        String code = e.getErrorCode() == null ? "" : e.getErrorCode().toUpperCase(Locale.ROOT);
        boolean client = e.getStatus().is4xxClientError() && e.getStatus() != HttpStatus.TOO_MANY_REQUESTS && e.getStatus() != HttpStatus.REQUEST_TIMEOUT;
        if (code.contains("REJECT") || code.contains("MODERATION") || code.contains("BLOCK") || code.contains("NSFW")) {
            if (w.state.canMoveTo(JobState.REJECTED)) move(w, JobState.REJECTED);
            w.reasonCode = "MODERATION_NOT_APPROVED";
            w.finishedAt = Instant.now();
            count("create.job.rejected", "kind", w.kind);
        } else if (client) {
            fail(w, FINAL_CODES.contains(code) ? code : "TARGET_CREATE_FAILED");
            if (w.state == JobState.FAILED_RETRYABLE) { /* keep: the user may fix and retry */ }
            w.payload.put("lastError", code.isEmpty() ? "client error" : code);
        } else {
            transientFailure(w, e);
        }
    }

    /** A server-side hiccup: wait with exponential backoff and jitter, give up to FAILED_RETRYABLE after the attempt cap. */
    private void transientFailure(W w, RuntimeException e) {
        w.attempts++;
        log.warn("[CREATE] job {} step failed (attempt {}): {}", w.id, w.attempts, e.toString());
        if (w.attempts >= props.getRetry().getMaxAttempts()) {
            fail(w, "TARGET_CREATE_FAILED");
            return;
        }
        long wait = Backoff.delaySeconds(w.attempts, props.getRetry().getBaseBackoffSeconds(), props.getRetry().getMaxBackoffSeconds(), random);
        w.nextAttemptAt = Instant.now().plusSeconds(wait);
        w.dirty = true;
    }

    static String hintFor(String code) {
        if (code == null) return null;
        return switch (code) {
            case "VIDEO_TOO_LARGE" -> "TRIM";
            case "UNSUPPORTED_FORMAT", "CORRUPT_FILE", "MEDIA_NOT_FOUND" -> "CHOOSE_ANOTHER";
            case "NETWORK_LOST", "UPLOAD_FAILED", "COMPRESSION_FAILED", "PROCESSING_FAILED" -> "RETRY_NOW";
            case "SERVER_BUSY", "TARGET_CREATE_FAILED" -> "RETRY_LATER";
            default -> null;
        };
    }

    private void removeTarget(W w) {
        try {
            if (("POST".equals(w.kind) || "REEL".equals(w.kind))) {
                CassandraPostService p = posts.getIfAvailable();
                if (p != null) p.purgeNow(w.targetId);   // a cancelled upload is a hard purge, never "Recently deleted"
            } else if ("STORY".equals(w.kind)) {
                CassandraStoryService s = stories.getIfAvailable();
                if (s != null) s.deleteStory(w.targetId, w.userId);
            } else if ("AVATAR".equals(w.kind) || "COVER".equals(w.kind)) {
                targets.undoProfileImage(w.snapshot());
            }
        } catch (RuntimeException e) {
            log.warn("[CREATE] target {} of cancelled job {} not removed: {}", w.targetId, w.id, e.getMessage());
        }
    }

    // ══════════════════════════════════════════════════════════════════════════
    //  state machine plumbing
    // ══════════════════════════════════════════════════════════════════════════

    /** Applies a transition or refuses it: {@code 409 ILLEGAL_TRANSITION}, logged. */
    private void move(W w, JobState to) {
        if (w.state == to) return;
        if (!w.state.canMoveTo(to)) {
            log.warn("[CREATE] illegal transition {} -> {} on job {} (refused)", w.state, to, w.id);
            meters.counter("create.job.illegal_transition", "from", w.state.name(), "to", to.name()).increment();
            throw illegal(w.state, to.name());
        }
        w.state = to;
        w.dirty = true;
        w.changedState = true;
    }

    private JobView save(W w) {
        JobRow row = w.row(null);
        List<ItemRow> items = store.items(row.id());
        int computed = progressOf(row, items);
        int pct = ProgressMath.monotonic(row.progressPct(), computed, props.getProgress().isMonotonic());
        if (row.state() == JobState.PUBLISHED) pct = 100;
        JobRow toSave = new JobRow(row.id(), row.userId(), row.kind(), row.state(), row.resumeState(), row.idempotencyKey(), pct,
                row.phasePct(), row.phase(), row.pausedReason(), row.failCode(), row.failHint(), row.reasonCode(), row.targetKind(),
                row.targetId(), row.attempts(), row.nextAttemptAt(), row.layoutJson(), row.payloadJson(), row.draftId(), row.version(),
                row.createdAt(), row.updatedAt(), row.finishedAt());
        if (!store.update(toSave)) {
            throw new AppException("The job changed while you were editing it. Try again.", HttpStatus.CONFLICT, "ILLEGAL_TRANSITION");
        }
        JobRow saved = store.find(row.id()).orElseThrow();
        if (w.changedState) {
            notifyOutcome(saved);
            count("create.job.state", "state", saved.state().name());
            analytics.recordMap("publish_job_state", Map.of("state", saved.state().name(),
                    "durationMs", Math.max(0, Duration.between(saved.createdAt(), Instant.now()).toMillis())));
        }
        progress.put(saved.id(), pct);
        emit(saved);
        return view(saved, items);
    }

    /** Notifications v2: tell the owner their upload is live / under review / not approved. Optional collaborator, best effort. */
    private ak.dev.nibras.app.post.cassandra.service.CassandraNotificationService outcomeNotifier;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setOutcomeNotifier(ak.dev.nibras.app.post.cassandra.service.CassandraNotificationService n) { this.outcomeNotifier = n; }

    void notifyOutcome(JobRow saved) {
        if (outcomeNotifier == null || saved.userId() == null) return;
        try {
            String kind = saved.kind() == null ? "" : saved.kind().toUpperCase(Locale.ROOT);
            if (!kind.equals("POST") && !kind.equals("REEL") && !kind.equals("STORY")) return;     // avatars / covers are not "uploads" in the inbox
            String noun = kind.equals("REEL") ? "reel" : kind.equals("STORY") ? "story" : "post";
            var type = switch (saved.state()) {
                case PUBLISHED -> ak.dev.nibras.app.common.notification.NotificationKind.CONTENT_PUBLISHED;
                case MODERATION_PENDING, REJECTED -> ak.dev.nibras.app.common.notification.NotificationKind.CONTENT_REVIEW;
                default -> null;
            };
            if (type == null) return;
            boolean published = saved.state() == JobState.PUBLISHED;
            String resourceType = published ? (kind.equals("REEL") ? "Reel" : kind.equals("STORY") ? "Story" : "Post") : "UploadJob";
            UUID resourceId = published && saved.targetId() != null ? saved.targetId() : saved.id();
            String body = published ? "Your " + noun + " is now live."
                    : saved.state() == JobState.REJECTED ? "Your " + noun + " wasn't approved." : "Your " + noun + " is under review.";
            outcomeNotifier.deliverAsync(new ak.dev.nibras.app.post.cassandra.service.CassandraNotificationService.DeliverRequest(
                    saved.userId(), type, published ? "Published" : "Upload update", body, null, resourceType, resourceId,
                    type.name() + ":" + saved.id() + ":" + saved.state().name()));
        } catch (RuntimeException e) {
            log.debug("[CREATE] outcome notification skipped: {}", e.getMessage());
        }
    }

    private void kickAfterCommit(UUID id) {
        Runnable r = () -> { try { executor.execute(() -> advanceById(id)); } catch (RuntimeException e) { log.debug("[CREATE] kick skipped: {}", e.getMessage()); } };
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override public void afterCommit() { r.run(); }
            });
        } else r.run();
    }

    private void emit(JobRow row) {
        Runnable r = () -> {
            try { events.publish(row.userId(), view(row, store.items(row.id()))); }
            catch (RuntimeException e) { log.debug("[CREATE] event for {} skipped: {}", row.id(), e.getMessage()); }
        };
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override public void afterCommit() { r.run(); }
            });
        } else r.run();
    }

    private static IllegalTransition illegal(JobState from, String action) { return new IllegalTransition(from, action); }

    /** {@code 409 ILLEGAL_TRANSITION} with the current state in the details. */
    static final class IllegalTransition extends AppException {
        IllegalTransition(JobState from, String action) {
            super("That is not possible while the job is " + from + " (" + action + ").", HttpStatus.CONFLICT, "ILLEGAL_TRANSITION",
                    Map.of("state", from.name(), "action", action));
        }
    }

    // ══════════════════════════════════════════════════════════════════════════
    //  views
    // ══════════════════════════════════════════════════════════════════════════

    JobView view(JobRow job, List<ItemRow> items) {
        boolean video = items.stream().anyMatch(ItemRow::video);
        JobState shown = job.state();
        int computed = progressOf(job, items);
        int cached = progress.get(job.id());
        int pct = shown == JobState.PUBLISHED ? 100 : Math.max(Math.max(job.progressPct(), computed), cached);
        pct = Math.min(shown == JobState.PUBLISHED ? 100 : 99, Math.max(0, pct));
        if (shown == JobState.PUBLISHED) pct = 100;
        String type = ProgressMath.typeOf(shown, video);
        return new JobView(job.id(), job.kind(), shown.name(), shown.label, type, pct, job.phase(), job.pausedReason(), job.failCode(),
                job.failHint(), shown == JobState.FAILED_RETRYABLE, job.targetKind(), job.targetId(), job.reasonCode(),
                actions(job), layoutView(job.layoutJson()), job.draftId(), items.stream().map(PublishJobService::itemView).toList(),
                job.createdAt(), job.updatedAt(), job.finishedAt());
    }

    private int progressOf(JobRow job, List<ItemRow> items) {
        JobState basis = switch (job.state()) {
            case PAUSED -> job.resumeState() == null ? JobState.UPLOADING : job.resumeState();
            case FAILED_RETRYABLE -> job.phase() == null ? JobState.UPLOADING : safeState(job.phase());
            default -> job.state();
        };
        List<ProgressMath.ItemProgress> ip = items.stream().map(i -> new ProgressMath.ItemProgress(i.video(),
                i.bytesTotal() == null ? 0 : i.bytesTotal(), i.bytesConfirmed(), i.compressPct(), PublishJobModel.I_READY.equals(i.state()))).toList();
        return ProgressMath.overall(basis, ip, props.getProgress());
    }

    private static JobState safeState(String s) {
        try { return JobState.valueOf(s); } catch (IllegalArgumentException e) { return JobState.UPLOADING; }
    }

    static ItemView itemView(ItemRow i) {
        return new ItemView(i.position(), i.mediaKind(), i.state(), i.bytesTotal(), i.bytesConfirmed(), i.mediaId(), i.imageId(),
                i.uploadSessionId(), i.contentHash(), i.width(), i.height(), i.durationMs(), i.fitMode(), new FocalView(i.focalX(), i.focalY()),
                i.altText(), i.failCode());
    }

    /** What the client may offer now (the user actions of spec section 5.3). */
    static List<String> actions(JobRow job) {
        return switch (job.state()) {
            case DRAFT -> List.of("continue", "delete");
            case PREPARING, COMPRESSING -> List.of("cancel");
            case UPLOADING -> List.of("pause", "cancel");
            case PROCESSING, MODERATION_PENDING -> List.of();
            case PUBLISHED -> List.of("view");
            case PAUSED -> List.of("resume", "cancel");
            case FAILED_RETRYABLE -> List.of("retry", "cancel");
            case FAILED_FINAL -> "TRIM".equals(job.failHint()) ? List.of("trim", "delete") : List.of("delete");
            case REJECTED -> List.of("appeal", "delete");
            case CANCELLED -> List.of();
        };
    }

    private LayoutView layoutView(String layoutJson) {
        if (layoutJson == null) return null;
        try {
            var n = json.readTree(layoutJson);
            return new LayoutView(n.hasNonNull("mode") ? n.get("mode").asText() : null, n.hasNonNull("frameMode") ? n.get("frameMode").asText() : null,
                    n.hasNonNull("frameRatio") ? n.get("frameRatio").asDouble() : null, n.hasNonNull("version") ? n.get("version").asInt() : 1);
        } catch (Exception e) { return null; }
    }

    // ══════════════════════════════════════════════════════════════════════════
    //  validation and building
    // ══════════════════════════════════════════════════════════════════════════

    private void validateShape(String kind, CreateJobRequest req, List<ItemSpec> specs) {
        int max = props.getLimits().getMaxItems();
        if (specs.size() > max) throw new BadRequestException("At most " + max + " items.", "TOO_MANY_ITEMS");
        for (ItemSpec s : specs) {
            if (s == null || s.mediaKind() == null) throw new BadRequestException("Every item needs a mediaKind (IMAGE or VIDEO).", "INVALID_ITEMS");
            String mk = s.mediaKind().trim().toUpperCase(Locale.ROOT);
            if (!mk.equals("IMAGE") && !mk.equals("VIDEO")) throw new BadRequestException("An item is an IMAGE or a VIDEO.", "INVALID_ITEMS");
            if (s.altText() != null && s.altText().length() > props.getLimits().getAltTextMax()) throw new BadRequestException("Alt text is too long.", "INVALID_ITEMS");
            if (s.focal() != null && (bad01(s.focal().x()) || bad01(s.focal().y()))) throw new BadRequestException("A focal point is 0 to 1.", "INVALID_ITEMS");
            if (s.bytesTotal() != null && s.bytesTotal() < 0) throw new BadRequestException("Sizes cannot be negative.", "INVALID_ITEMS");
        }
        boolean anyVideo = specs.stream().anyMatch(s -> "VIDEO".equalsIgnoreCase(s.mediaKind()));
        switch (kind) {
            case "POST" -> {
                boolean text = req.post() != null && req.post().text() != null && !req.post().text().isBlank();
                if (specs.isEmpty() && !text) throw new BadRequestException("A post needs text or at least one photo or video.", "INVALID_ITEMS");
            }
            case "REEL" -> {
                if (specs.size() != 1 || !anyVideo) throw new BadRequestException("A reel is exactly one video.", "INVALID_ITEMS");
                Integer d = specs.get(0).durationMs();
                if (d != null && d > props.getLimits().getReelMaxSeconds() * 1000L) throw new BadRequestException("A reel can be at most " + props.getLimits().getReelMaxSeconds() + " seconds.", "INVALID_ITEMS");
            }
            case "STORY" -> {
                if (specs.size() > 1) throw new BadRequestException("A story has one photo or video.", "INVALID_ITEMS");
                if (specs.isEmpty() && (req.story() == null || req.story().textContent() == null || req.story().textContent().isBlank()))
                    throw new BadRequestException("A text story needs its text.", "INVALID_ITEMS");
                if (!specs.isEmpty() && specs.get(0).durationMs() != null && specs.get(0).durationMs() > props.getLimits().getStoryMaxSeconds() * 1000L)
                    throw new BadRequestException("A story video can be at most " + props.getLimits().getStoryMaxSeconds() + " seconds.", "INVALID_ITEMS");
            }
            case "HIGHLIGHT" -> {
                if (!specs.isEmpty()) throw new BadRequestException("A highlight has no uploads; it groups existing stories.", "INVALID_ITEMS");
                if (req.highlight() == null || req.highlight().title() == null || req.highlight().title().isBlank()) throw new BadRequestException("A highlight needs a title.", "INVALID_ITEMS");
            }
            case "AVATAR", "COVER" -> {
                if (specs.size() != 1 || anyVideo) throw new BadRequestException("This is exactly one photo.", "INVALID_ITEMS");
            }
            case "CHAT_ATTACHMENT" -> {
                if (req.chat() == null || req.chat().attachmentId() == null) throw new BadRequestException("A chat job needs the attachment id.", "INVALID_ITEMS");
                if (!specs.isEmpty()) throw new BadRequestException("The chat attachment pipeline owns the upload; the job only mirrors it.", "INVALID_ITEMS");
            }
            default -> throw new BadRequestException("Unknown kind.", "INVALID_KIND");
        }
    }

    private static boolean bad01(Double v) { return v == null || v.isNaN() || v < 0 || v > 1; }

    /** Validates the layout choice against the items and resolves the frame ratio (null while sizes are unknown). */
    private PostLayoutDto resolveLayout(String kind, List<ItemSpec> specs, LayoutSpec requested) {
        if (!"POST".equals(kind) && !"REEL".equals(kind) && !"STORY".equals(kind)) {
            if (requested != null && (requested.mode() != null || requested.frameMode() != null)) throw new BadRequestException("A layout only applies to posts.", "LAYOUT_INVALID");
            return null;
        }
        if (specs.isEmpty()) return null;
        List<LayoutService.Candidate> c = specs.stream().map(s -> new LayoutService.Candidate(s.mediaKind(),
                s.width() == null ? 0 : s.width(), s.height() == null ? 0 : s.height(), s.durationMs(), s.fitMode())).toList();
        return layouts.resolve(c, requested == null ? null : requested.mode(), requested == null ? null : requested.frameMode(), 1);
    }

    private String layoutJson(PostLayoutDto layout, LayoutSpec requested) {
        if (layout == null) return null;
        ObjectNode n = json.createObjectNode();
        n.put("mode", layout.mode());
        n.put("frameMode", layout.frameMode());
        if (layout.frameRatio() == null) n.putNull("frameRatio"); else n.put("frameRatio", layout.frameRatio());
        n.put("version", layout.version());
        return n.toString();
    }

    private String payloadJson(CreateJobRequest req) {
        ObjectNode n = json.createObjectNode();
        if (req.post() != null) n.set("post", json.valueToTree(req.post()));
        if (req.story() != null) n.set("story", json.valueToTree(req.story()));
        if (req.highlight() != null) n.set("highlight", json.valueToTree(req.highlight()));
        if (req.chat() != null) n.set("chat", json.valueToTree(req.chat()));
        return n.toString();
    }

    private ItemRow itemOf(UUID jobId, int position, ItemSpec s) {
        String fit = s.fitMode() == null || s.fitMode().isBlank() ? "FIT" : s.fitMode().trim().toUpperCase(Locale.ROOT);
        if (!Set.of("FIT", "FILL", "EXPAND", "PAN").contains(fit)) throw new BadRequestException("Unknown fit mode " + s.fitMode() + ".", "LAYOUT_INVALID");
        double fx = s.focal() == null || s.focal().x() == null ? 0.5 : s.focal().x();
        double fy = s.focal() == null || s.focal().y() == null ? 0.5 : s.focal().y();
        return new ItemRow(UUID.randomUUID(), jobId, position, s.mediaKind().trim().toUpperCase(Locale.ROOT),
                s.bytesTotal() == null || s.bytesTotal() <= 0 ? null : s.bytesTotal(), 0, PublishJobModel.I_PENDING, null, null, null, null,
                s.contentHash(), s.width() != null && s.width() > 0 ? s.width() : null, s.height() != null && s.height() > 0 ? s.height() : null,
                s.durationMs(), fit, fx, fy, s.altText(), 0, null);
    }

    private String validKey(String key) {
        if (key == null || key.isBlank()) throw new BadRequestException("The Idempotency-Key header is required.", "IDEMPOTENCY_KEY_REQUIRED");
        String k = key.trim();
        if (k.length() < 8 || k.length() > 64 || !k.matches("[A-Za-z0-9._:\\-]+")) {
            throw new BadRequestException("The Idempotency-Key must be 8 to 64 characters (letters, digits, . _ : -).", "IDEMPOTENCY_KEY_REQUIRED");
        }
        return k;
    }

    private static JobState parsePhase(String raw) {
        if (raw == null) throw new BadRequestException("Send a phase.", "INVALID_ITEMS");
        try {
            JobState s = JobState.valueOf(raw.trim().toUpperCase(Locale.ROOT));
            if (!s.clientPhase()) throw new BadRequestException("A client phase is PREPARING, COMPRESSING or UPLOADING.", "INVALID_ITEMS");
            return s;
        } catch (IllegalArgumentException e) {
            throw new BadRequestException("Unknown phase " + raw + ".", "INVALID_ITEMS");
        }
    }

    private static Integer positive(Integer given, Integer fallback) { return given != null && given > 0 ? given : fallback; }

    private static int payloadInt(ObjectNode payload, String field) { return payload.hasNonNull(field) ? payload.get(field).asInt() : 0; }

    private static ItemRow withState(ItemRow i, String state, String failCode) {
        return new ItemRow(i.id(), i.jobId(), i.position(), i.mediaKind(), i.bytesTotal(), i.bytesConfirmed(), state, i.uploadId(), i.mediaId(),
                i.imageId(), i.uploadSessionId(), i.contentHash(), i.width(), i.height(), i.durationMs(), i.fitMode(), i.focalX(), i.focalY(),
                i.altText(), i.compressPct(), failCode);
    }

    private static ItemRow withCompress(ItemRow i, int pct) {
        return new ItemRow(i.id(), i.jobId(), i.position(), i.mediaKind(), i.bytesTotal(), i.bytesConfirmed(), i.state(), i.uploadId(), i.mediaId(),
                i.imageId(), i.uploadSessionId(), i.contentHash(), i.width(), i.height(), i.durationMs(), i.fitMode(), i.focalX(), i.focalY(),
                i.altText(), pct, i.failCode());
    }

    private void requireEnabled() {
        if (!props.isEnabled()) throw new AppException("The create flow is switched off.", HttpStatus.NOT_FOUND, "CREATE_DISABLED");
    }

    private JobRow owned(UUID userId, UUID id) {
        return store.findOwned(id, userId).orElseThrow(() -> new AppException("Job not found.", HttpStatus.NOT_FOUND, "JOB_NOT_FOUND"));
    }

    /** Owned and locked for the transaction (waits for the sweeper if it holds the row). */
    private JobRow lockOwned(UUID userId, UUID id) {
        owned(userId, id);
        return store.lock(id).orElseThrow(() -> new AppException("Job not found.", HttpStatus.NOT_FOUND, "JOB_NOT_FOUND"));
    }

    private void count(String name, String tag, String value) {
        try { meters.counter(name, tag, value).increment(); } catch (RuntimeException ignored) { /* metrics are optional */ }
    }

    // ══════════════════════════════════════════════════════════════════════════
    //  a mutable working copy of a job row
    // ══════════════════════════════════════════════════════════════════════════

    private static final com.fasterxml.jackson.databind.ObjectMapper PAYLOAD = new com.fasterxml.jackson.databind.ObjectMapper();

    /** Mutable copy: transitions and field changes accumulate here and become one compare-and-set update. */
    static final class W {
        UUID id, userId, targetId, draftId;
        String kind, idempotencyKey, phase, pausedReason, failCode, failHint, reasonCode, targetKind, layoutJson;
        JobState state, resumeState;
        int progressPct, phasePct, attempts, version;
        Instant nextAttemptAt, createdAt, updatedAt, finishedAt;
        ObjectNode payload;
        boolean dirty, changedState;

        static W of(JobRow r) {
            W w = new W();
            w.id = r.id(); w.userId = r.userId(); w.kind = r.kind(); w.state = r.state(); w.resumeState = r.resumeState();
            w.idempotencyKey = r.idempotencyKey(); w.progressPct = r.progressPct(); w.phasePct = r.phasePct(); w.phase = r.phase();
            w.pausedReason = r.pausedReason(); w.failCode = r.failCode(); w.failHint = r.failHint(); w.reasonCode = r.reasonCode();
            w.targetKind = r.targetKind(); w.targetId = r.targetId(); w.attempts = r.attempts(); w.nextAttemptAt = r.nextAttemptAt();
            w.layoutJson = r.layoutJson(); w.draftId = r.draftId(); w.version = r.version(); w.createdAt = r.createdAt();
            w.updatedAt = r.updatedAt(); w.finishedAt = r.finishedAt();
            try {
                var n = r.payloadJson() == null ? null : PAYLOAD.readTree(r.payloadJson());
                w.payload = n != null && n.isObject() ? (ObjectNode) n : PAYLOAD.createObjectNode();
            } catch (Exception e) { w.payload = PAYLOAD.createObjectNode(); }
            return w;
        }

        /** The row as it stands now (for the targets, which only read it). */
        JobRow snapshot() { return row(null); }

        JobRow row(JobRow unusedBase) {
            return new JobRow(id, userId, kind, state, resumeState, idempotencyKey, progressPct, phasePct, phase, pausedReason, failCode,
                    failHint, reasonCode, targetKind, targetId, attempts, nextAttemptAt, layoutJson, payload.toString(), draftId, version,
                    createdAt, updatedAt, finishedAt);
        }
    }
}
