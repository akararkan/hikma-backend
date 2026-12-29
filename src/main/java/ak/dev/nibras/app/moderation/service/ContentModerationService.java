package ak.dev.nibras.app.moderation.service;

import ak.dev.nibras.app.admin.moderation.ModerationRecorder;
import ak.dev.nibras.app.admin.moderation.PlatformKeywordService;
import ak.dev.nibras.app.common.exception.BadRequestException;
import ak.dev.nibras.app.common.exception.ContentRejectedException;
import ak.dev.nibras.app.common.messages.ModerationMessages;
import ak.dev.nibras.app.moderation.ModerationProperties;
import ak.dev.nibras.app.moderation.client.InferenceUnavailableException;
import ak.dev.nibras.app.moderation.client.ModerationInferenceClient;
import ak.dev.nibras.app.moderation.client.ScoreResult;
import ak.dev.nibras.app.moderation.engine.FieldDecision;
import ak.dev.nibras.app.moderation.engine.ModerationDecisionEngine;
import ak.dev.nibras.app.moderation.engine.ModerationSettingsService;
import ak.dev.nibras.app.moderation.engine.ModerationThresholds;
import ak.dev.nibras.app.moderation.entity.ModerationCase;
import ak.dev.nibras.app.moderation.entity.ModerationCaseField;
import ak.dev.nibras.app.moderation.enums.FallbackPolicy;
import ak.dev.nibras.app.moderation.enums.ModeratedEntityType;
import ak.dev.nibras.app.moderation.enums.ModerationLabel;
import ak.dev.nibras.app.moderation.enums.ModerationStatus;
import ak.dev.nibras.app.moderation.enums.ModerationVerdict;
import ak.dev.nibras.app.moderation.repository.ModerationCaseRepository;
import ak.dev.nibras.app.moderation.text.rules.TextMod;
import ak.dev.nibras.app.moderation.text.service.TextModerationService;
import ak.dev.nibras.app.moderation.worker.ModerationEventPublisher;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * The gateway every content-creating surface calls. This is the "quarantine by
 * default, publish by exception" rule of MODERATION_ROADMAP.md §3.1 made
 * concrete.
 *
 * <h3>Order of operations</h3>
 * <ol>
 *   <li><b>Blocklist first</b> (§8.2) — a hard deny-list hit rejects without ever
 *       calling the model, saving both latency and inference load. A soft flag
 *       forces at least review.</li>
 *   <li><b>Inline scoring</b> — one batched {@code /v1/score/batch} call for all
 *       fields, bounded by the entity type's inline budget (§5.3). Most clean
 *       content clears here, inside the original request, and publishes exactly
 *       as it did before this system existed.</li>
 *   <li><b>Deferred</b> — if the model is slow, borderline, or down, the case
 *       stays {@code PENDING}, a {@code moderation.requested} message goes to the
 *       queue, and the SLA sweeper backstops it (§5.6). The content service
 *       persists the unit in its held representation and skips publication side
 *       effects; the applier runs them when the verdict lands.</li>
 * </ol>
 *
 * <p>The hold duration is a <b>maximum wait, not a fixed delay</b> (§5.2). Nobody
 * waits 30 seconds for a comment that clears in 80ms.</p>
 *
 * <p>Submission runs in its own transaction ({@code REQUIRES_NEW}). Content
 * services call this from inside their own write transaction, and the case row —
 * including a rejection — must survive even when the caller then rolls back;
 * losing the record of why something was refused would make the decision
 * unexplainable, which §3.3 forbids.</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ContentModerationService {

    /**
     * How long a deferred attempt waits before it may settle a case, giving the
     * caller time to finish writing the content row it will be applied to. Well
     * inside every hold ceiling (the shortest is 5s for live chat, which never
     * takes this path at all).
     */
    private static final int GRACE_SECONDS = 2;

    private final ModerationCaseRepository caseRepository;
    private final ak.dev.nibras.app.moderation.repository.ModerationCaseStore caseStore;
    private final ModerationInferenceClient inferenceClient;
    private final ModerationDecisionEngine decisionEngine;
    private final ModerationSettingsService settings;
    private final ModerationApplierRegistry applierRegistry;
    private final ModerationNotifier notifier;
    private final ModerationRecorder moderationRecorder;
    private final PlatformKeywordService platformKeywords;
    private final ModerationEventPublisher eventPublisher;
    private final ModerationProperties properties;
    private final ObjectMapper objectMapper;
    /** Text moderation v2 (docs/moderation/): per-surface mode off, shadow, lexicon_only, enforce; everything starts off. */
    private final TextModerationService textModeration;

    /**
     * Own proxy, so {@link #submitOrThrow} enters {@link #submit} through Spring's
     * transaction interceptor instead of as a plain self-invocation.
     *
     * <p>This is load-bearing, not ceremony. Without it {@code submit}'s
     * {@code REQUIRES_NEW} would be silently ignored: called from another service's
     * own transaction (research publish, Q&A create), the case row would join that
     * transaction, and the {@code CONTENT_REJECTED} exception {@code submitOrThrow}
     * raises would roll the caller back — taking the record of <em>why</em> the
     * content was refused with it. A decision nobody can explain is exactly what
     * §3.3 forbids.</p>
     */
    @org.springframework.beans.factory.annotation.Autowired
    @org.springframework.context.annotation.Lazy
    private ContentModerationService self;

    // ── entry point for content surfaces ────────────────────────────────

    /**
     * Scores a submission and returns the verdict. Never throws for policy
     * reasons — the caller decides what a rejection means for its own HTTP
     * contract (a post refuses with 400, a live-chat line is silently dropped).
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public ModerationOutcome submit(ModerationSubmission submission) {
        ModeratedEntityType type = submission.entityType();

        if (!settings.enabled(type)) {
            // Model scoring is off, but the deny-list is a separate, instant lever
            // (§8.2) and predates this system on several of these surfaces.
            // Turning off the classifier must not quietly turn off the blocklist.
            return blocklistOnly(submission);
        }
        if (submission.empty()) {
            // Media-only content. There is nothing for a text classifier to say
            // about it; image/video moderation is explicitly out of scope (§14).
            return ModerationOutcome.passthrough(ModerationOutcome.REASON_NO_TEXT);
        }

        ModerationCase moderationCase = openCase(submission, type);

        // 1. Deny-list pass — instant, in-process, no model call (§8.2). It always runs first, before anything of text moderation v2.
        Map<String, FieldDecision> blocklist = screenBlocklist(submission);
        FieldDecision hardHit = blocklist.values().stream()
                .filter(decision -> decision.verdict() == ModerationVerdict.REJECT)
                .findFirst().orElse(null);
        if (hardHit != null) {
            // v2 never writes the text of a field it reads (X13): fields of an enforced surface are kept out of moderation_case_fields.
            settle(moderationCase, ModerationStatus.REJECTED, ModerationOutcome.REASON_BLOCKLIST,
                    "system", null, submission, blocklist, textModeration.enforcedFields(submission, submission.reply()));
            platformKeywords.recordHit(type.name(), submission.entityRef(),
                    submission.authorId(), hardHit.blocklistHit());
            return toOutcome(moderationCase);
        }

        // 2. Text moderation v2 (a no-op unless a surface of this submission is not "off"). Never throws.
        TextModerationService.SubmissionResult v2 = textModeration.evaluate(submission, submission.reply());
        if (v2.worst() == null && v2.handled().isEmpty()) {
            return scoreWithLegacyPipeline(moderationCase, submission, type, blocklist, Set.of(), null);
        }

        // v2 acts on this submission: its decision for the enforced fields REPLACES the old scorer for them (the deny-list above already ran).
        TextModerationService.Verdict worst = v2.worst();
        boolean v2Final = worst != null && worst.rank() >= TextMod.ACTIONS.indexOf("hold");      // hold, block, escalate: nothing left for the old scorer to add
        ModerationOutcome out = scoreWithLegacyPipeline(moderationCase, submission, type, blocklist, v2.handled(), worst, v2Final);
        textModeration.attachCase(v2.decisionIds(), moderationCase.getId());
        ak.dev.nibras.app.moderation.text.api.TextResponseExtras.remember(out);
        return out;
    }

    private ModerationOutcome scoreWithLegacyPipeline(ModerationCase moderationCase, ModerationSubmission submission, ModeratedEntityType type,
                                                      Map<String, FieldDecision> blocklist, Set<String> handled, TextModerationService.Verdict v2) {
        return scoreWithLegacyPipeline(moderationCase, submission, type, blocklist, handled, v2, false);
    }

    /**
     * Steps 2 and 3 of the old pipeline (inline scoring, deferral), for the fields v2 did not replace; and, when v2 decided, its action merged in as the
     * worst of the two. With every field handled by v2 and no old scoring needed, a model outage can never reach the old fail-closed path.
     */
    private ModerationOutcome scoreWithLegacyPipeline(ModerationCase moderationCase, ModerationSubmission submission, ModeratedEntityType type,
                                                      Map<String, FieldDecision> blocklist, Set<String> handled, TextModerationService.Verdict v2,
                                                      boolean v2Final) {
        ModerationVerdict v2Verdict = v2 == null ? ModerationVerdict.APPROVE : v2Verdict(v2);
        ModerationOutcome.TextExtras extras = v2 == null ? null : extras(v2);
        try {
            Map<String, FieldDecision> decisions;
            String modelVersion;
            if (v2Final || allHandled(submission, handled)) {
                // nothing for the old scorer: only the deny-list's soft flags speak for the fields v2 replaced
                decisions = new LinkedHashMap<>();
                for (ModerationTextField field : submission.textFields()) {
                    decisions.put(field.name(), decisionEngine.merge(FieldDecision.approved(), blocklist.get(field.name())));
                }
                modelVersion = "text-v2";
            } else {
                decisions = scoreInline(submission, type, blocklist, handled);
                modelVersion = inferenceClient.currentModelVersion();
            }
            ModerationVerdict verdict = aggregate(decisions).worstOf(v2Verdict);
            String reason = v2Final || (v2 != null && v2Verdict != ModerationVerdict.APPROVE) ? ModerationOutcome.REASON_TEXT_V2 : ModerationOutcome.REASON_MODEL;
            settle(moderationCase, verdict.toStatus(), reason, "system", modelVersion, submission, decisions, handled);
            recordSoftFlags(submission, blocklist);
            ModerationOutcome outcome = toOutcome(moderationCase);
            // the extras ride along only when the verdict is v2's (a refusal by the old scorer keeps today's plain envelope)
            return extras != null && (reason.equals(ModerationOutcome.REASON_TEXT_V2) || verdict == ModerationVerdict.APPROVE) ? outcome.withText(extras) : outcome;

        } catch (InferenceUnavailableException unavailable) {
            // 3. No verdict from the OLD scorer (only reachable when some field is still on the old pipeline). Do NOT silently approve (§7.4) — leave
            //    it PENDING, hand it to the queue, and let the sweeper apply the fallback policy if the retry never lands.
            log.debug("[MODERATION] inline scoring unavailable for {} {}: {}",
                    type, submission.entityRef(), unavailable.getMessage());
            persistFields(moderationCase, submission, blocklist, handled);
            caseStore.save(moderationCase);

            eventPublisher.publishModerationRequested(moderationCase.getId(), type,
                    submission.entityRef());
            ModerationOutcome pending = toOutcome(moderationCase);
            return extras != null ? pending.withText(extras) : pending;
        }
    }

    private static boolean allHandled(ModerationSubmission submission, Set<String> handled) {
        return !handled.isEmpty() && submission.textFields().stream().allMatch(f -> handled.contains(f.name()));
    }

    /** allow, nudge and limit publish; hold waits for a person; block and escalate refuse. */
    private static ModerationVerdict v2Verdict(TextModerationService.Verdict v) {
        return switch (v.action()) {
            case "hold" -> ModerationVerdict.REVIEW;
            case "block", "escalate" -> ModerationVerdict.REJECT;
            default -> ModerationVerdict.APPROVE;
        };
    }

    /** What v2 adds to the outcome, or null when it has nothing to say (an allow without a care card or a hint). */
    private static ModerationOutcome.TextExtras extras(TextModerationService.Verdict v) {
        boolean limited = v.action().equals("limit");
        if (v.action().equals("allow") && !v.supportCard() && v.hint() == null) return null;
        return new ModerationOutcome.TextExtras(v.decisionId(), v.messageKey(), v.appealable() && !v.escalated(), limited, v.supportCard(), v.hint(),
                v.escalated(), v.surface());
    }

    /**
     * Convenience for surfaces that want the classic "refuse the write" contract
     * — the same shape {@code PlatformKeywordService.blockOrFlag} already gave
     * post/comment/story creates.
     *
     * <p>Deliberately NOT transactional itself, and it goes through {@link #self}:
     * the case row must be committed <em>before</em> this throws, or the rejection
     * would be rolled back along with the caller.</p>
     *
     * @throws BadRequestException {@code CONTENT_REJECTED} when the verdict blocks
     */
    public ModerationOutcome submitOrThrow(ModerationSubmission submission) {
        ModerationOutcome outcome = self.submit(submission);
        if (outcome.rejected()) {
            throw rejection(outcome);
        }
        return outcome;
    }

    /**
     * For surfaces that have <b>no held representation</b> — share captions,
     * highlight titles, story-poll prose, research and Q&amp;A
     * sub-resource text. These rows carry no status column and have no
     * {@link ModerationApplier}, so nothing would ever revisit a held verdict:
     * anything but a clean pass has to be refused at the door or it publishes
     * permanently unreviewed.
     *
     * <p>{@link #submitOrThrow} is wrong for them. It only refuses an outright
     * REJECT, so a borderline score — or an inference outage, which returns
     * PENDING — would sail straight through.</p>
     *
     * <p>The cost is a stricter surface: a caption the model is merely unsure
     * about is refused rather than queued. For one-line annotations that is the
     * right trade; the author edits and resubmits, and the alternative is
     * permanently unreviewable text.</p>
     *
     * @throws BadRequestException {@code CONTENT_REJECTED} on any non-approved verdict
     */
    public ModerationOutcome submitOrRefuse(ModerationSubmission submission) {
        ModerationOutcome outcome = self.submit(submission);
        if (!outcome.approved()) {
            throw rejection(outcome);
        }
        return outcome;
    }

    /**
     * The refusal for a verdict that is not a publish: today's {@code 400 CONTENT_REJECTED}, and when text moderation v2 decided it also
     * {@code messageKey}, {@code decisionId} and {@code appealable} (names get {@code mod.blockName}). A v2 hold on a surface that has no held
     * representation is refused as a block (the decision stays a hold and can be appealed). Callers that build their own exception use this too.
     */
    public BadRequestException rejection(ModerationOutcome outcome) {
        if (outcome != null && outcome.decisionId() != null) {
            String key = outcome.messageKey() != null && outcome.messageKey().startsWith("mod.block") ? outcome.messageKey() : ModerationMessages.KEY_BLOCK;
            String message = key.equals(ModerationMessages.KEY_BLOCK_NAME) ? ModerationMessages.TEXT_BLOCK_NAME_MSG : ModerationMessages.CONTENT_REJECTED_MSG;
            return new ContentRejectedException(message, ModerationMessages.CONTENT_REJECTED, key, outcome.decisionId(), outcome.appealable());
        }
        return new BadRequestException(ModerationMessages.CONTENT_REJECTED_MSG, ModerationMessages.CONTENT_REJECTED);
    }

    // ── deferred paths (queue worker, SLA sweeper, admin) ───────────────

    /**
     * Re-attempts scoring for a case the inline pass could not decide. Called by
     * the queue worker; safe to call repeatedly.
     *
     * @return the case's status after the attempt
     */
    @Transactional
    public ModerationStatus rescore(UUID caseId) {
        ModerationCase moderationCase = caseStore.findWithFields(caseId).orElse(null);
        if (moderationCase == null) {
            log.debug("[MODERATION] rescore skipped — case {} is gone", caseId);
            return null;
        }
        if (moderationCase.getEntityType() == ModeratedEntityType.MEDIA_IMAGE) {
            // Image cases hold a URL, not text — "rescoring" one would send that
            // URL through the TEXT model, which scores it clean and quietly
            // auto-approves a flagged image. Only a human decides these.
            return moderationCase.getStatus();
        }
        if (moderationCase.getStatus() != ModerationStatus.PENDING && !neverScored(moderationCase)) {
            // Already decided by another attempt, the sweeper, or an admin.
            applyIfNeeded(moderationCase);
            return moderationCase.getStatus();
        }

        // The queue message is published when submit()'s REQUIRES_NEW transaction
        // commits, which is BEFORE the caller has written the content row — a
        // Cassandra insert has no transaction to ride on at all. A worker that
        // wins that race decides the case, finds no content to flip, and
        // applyIfNeeded still stamps appliedAt: the post would stay held forever
        // with a verdict nobody ever applied. Deferring the first attempt past a
        // short grace window costs nothing (the inline path already handles the
        // fast case) and removes the race for all ten appliers at once.
        if (moderationCase.getSubmittedAt() != null
                && moderationCase.getSubmittedAt().isAfter(LocalDateTime.now().minusSeconds(GRACE_SECONDS))) {
            return ModerationStatus.PENDING;
        }

        ModeratedEntityType type = moderationCase.getEntityType();
        moderationCase.setAttempts(moderationCase.getAttempts() + 1);

        try {
            List<ModerationInferenceClient.BatchItem> items = moderationCase.getFields().stream()
                    // Same word-floor as the inline path: unsent → result==null
                    // → APPROVE below, with the stored blocklist flag still merged.
                    .filter(field -> modelScorable(field.getText()))
                    .map(field -> new ModerationInferenceClient.BatchItem(
                            field.getId().toString(), field.getText()))
                    .toList();
            List<ScoreResult> results = inferenceClient.scoreBatch(items, settings.holdCeiling(type));
            ModerationThresholds thresholds = settings.thresholds(type);

            Map<String, ScoreResult> byId = new LinkedHashMap<>();
            results.forEach(result -> byId.put(result.fieldId(), result));

            ModerationVerdict verdict = ModerationVerdict.APPROVE;
            for (ModerationCaseField field : moderationCase.getFields()) {
                ScoreResult result = byId.get(field.getId().toString());
                FieldDecision decision = result == null
                        ? FieldDecision.approved()
                        : decisionEngine.decide(result.scores(), thresholds);
                if (field.getBlocklistHit() != null) {
                    decision = decisionEngine.merge(decision,
                            FieldDecision.softFlagged(field.getBlocklistHit()));
                }
                writeFieldDecision(field, decision);
                verdict = verdict.worstOf(decision.verdict());
            }

            moderationCase.setModelVersion(inferenceClient.currentModelVersion());
            settleCase(moderationCase, verdict.toStatus(), ModerationOutcome.REASON_MODEL, "system");
            caseStore.save(moderationCase);
            applyIfNeeded(moderationCase);
            return moderationCase.getStatus();

        } catch (InferenceUnavailableException unavailable) {
            caseStore.save(moderationCase);
            log.debug("[MODERATION] rescore attempt {} failed for case {}: {}",
                    moderationCase.getAttempts(), caseId, unavailable.getMessage());
            return ModerationStatus.PENDING;
        }
    }

    /**
     * The §5.6 fallback: the hold window expired with no verdict. Fail-closed
     * routes to the review queue with an SLA-breached flag; fail-open publishes
     * and flags for priority review.
     */
    @Transactional
    public void applyFallback(ModerationCase moderationCase) {
        FallbackPolicy policy = settings.fallback(moderationCase.getEntityType());
        ModerationStatus resolved = policy == FallbackPolicy.FAIL_OPEN_SHADOW
                ? ModerationStatus.APPROVED
                : ModerationStatus.IN_REVIEW;

        moderationCase.setSlaBreached(true);
        settleCase(moderationCase, resolved, ModerationOutcome.REASON_SLA_BREACH, "system");
        caseStore.save(moderationCase);
        applyIfNeeded(moderationCase);

        log.warn("[MODERATION] SLA breach — {} {} held past deadline, policy {} → {}",
                moderationCase.getEntityType(), moderationCase.getEntityRef(), policy, resolved);
    }

    /**
     * True for a case sitting in {@code IN_REVIEW} that the classifier never
     * actually saw — it landed there because its hold window expired while the
     * inference service was unreachable, not because a score was borderline.
     *
     * <p>Re-scoring those is safe and is the point: after an outage the review
     * queue fills with content nobody has an opinion about, and asking a human to
     * hand-judge a backlog the model could settle in milliseconds is wasted work.
     * A case that reached {@code IN_REVIEW} on a real {@code MODEL} verdict is
     * excluded — the model has already spoken and a human is the escalation.</p>
     */
    private boolean neverScored(ModerationCase moderationCase) {
        return moderationCase.getStatus() == ModerationStatus.IN_REVIEW
                && ModerationOutcome.REASON_SLA_BREACH.equals(moderationCase.getReasonCode())
                && moderationCase.getModelVersion() == null;
    }

    /** An admin decided the case from the review queue (§12.1). */
    @Transactional
    public ModerationCase decideManually(UUID caseId, boolean approve, String reason, UUID adminId) {
        ModerationCase moderationCase = caseStore.findWithFields(caseId)
                .orElseThrow(() -> new BadRequestException(
                        ModerationMessages.MODERATION_CASE_NOT_FOUND_MSG.formatted(caseId),
                        ModerationMessages.MODERATION_CASE_NOT_FOUND));

        moderationCase.setReason(reason);
        settleCase(moderationCase,
                approve ? ModerationStatus.APPROVED : ModerationStatus.REJECTED,
                ModerationOutcome.REASON_ADMIN,
                adminId == null ? "admin" : adminId.toString());
        // A manual decision supersedes an SLA breach: a human has now looked.
        moderationCase.setSlaBreached(false);

        // Clear both stamps so the applier actually re-runs. Content that cleared
        // INLINE is already marked applied — the caller published it — so without
        // this an admin reversing that approval would flip the case row, write an
        // audit entry, and change nothing about the content itself: it would stay
        // visible, stay in Elasticsearch, keep its counters, and the author would
        // never be told. A reversal that silently does nothing is worse than no
        // reversal button at all.
        moderationCase.setAppliedAt(null);
        moderationCase.setNotifiedAt(null);
        caseStore.save(moderationCase);
        applyIfNeeded(moderationCase);
        return moderationCase;
    }

    /**
     * Drives the applier for a decided case, and records that it succeeded.
     * Idempotent: a case already applied is skipped, so the sweeper can safely
     * re-drive anything whose first attempt failed.
     */
    @Transactional
    public void applyIfNeeded(ModerationCase moderationCase) {
        if (moderationCase.getAppliedAt() != null) return;
        if (!moderationCase.getStatus().terminal()
                && moderationCase.getStatus() != ModerationStatus.IN_REVIEW) {
            return;
        }

        Optional<ModerationApplier> applier = applierRegistry.forType(moderationCase.getEntityType());
        try {
            switch (moderationCase.getStatus()) {
                case APPROVED -> applier.ifPresent(a -> a.onApproved(moderationCase));
                case REJECTED -> applier.ifPresent(a -> a.onRejected(moderationCase));
                case IN_REVIEW -> applier.ifPresent(a -> a.onInReview(moderationCase));
                default -> {
                    return;
                }
            }
            // IN_REVIEW is not "applied" — it is still waiting on a human — but the
            // author does need to be told once, and the applier's onInReview has run.
            if (moderationCase.getStatus().terminal()) {
                moderationCase.setAppliedAt(LocalDateTime.now());
            }
            moderationCase.setApplyError(null);
            // IN_REVIEW never stamps appliedAt — it is not terminal — so without a
            // separate notified marker every re-drive would send the author another
            // "your content is being reviewed" bell for the same case.
            if (moderationCase.getNotifiedAt() == null) {
                notifier.notifyAuthor(moderationCase);
                moderationCase.setNotifiedAt(LocalDateTime.now());
            }
            caseStore.save(moderationCase);

        } catch (Exception ex) {
            // Leave appliedAt null so the sweeper retries; a verdict that never
            // reaches the content row is the worst failure mode this system has.
            moderationCase.setApplyError(truncate(ex.getMessage(), 300));
            caseStore.save(moderationCase);
            log.error("[MODERATION] apply failed for {} {} (case {}): {}",
                    moderationCase.getEntityType(), moderationCase.getEntityRef(),
                    moderationCase.getId(), ex.getMessage());
        }
    }

    // ── read helpers used by content read paths and the admin API ───────

    /** Latest verdict for a content unit, for surfaces that gate reads on it. */
    @Transactional(readOnly = true)
    public Optional<ModerationCase> latestCase(ModeratedEntityType type, String entityRef) {
        return caseRepository.findFirstByEntityTypeAndEntityRefOrderByRevisionDesc(type, entityRef);
    }

    /** Convenience: has this unit cleared? Unknown units are treated as approved. */
    @Transactional(readOnly = true)
    public boolean isApproved(ModeratedEntityType type, String entityRef) {
        return latestCase(type, entityRef)
                .map(moderationCase -> moderationCase.getStatus() == ModerationStatus.APPROVED)
                .orElse(true);
    }

    // ── internals ───────────────────────────────────────────────────────

    /**
     * Marks every still-open case for this content as superseded by a newer
     * revision: decided, applied, and out of both the retry scan and the SLA
     * sweep. Nothing is published or hidden on their behalf — the new case owns
     * the outcome now.
     */
    private void supersedeOpenCases(ModeratedEntityType type, String entityRef, int newRevision) {
        for (ModerationCase stale :
                caseRepository.findByEntityTypeAndEntityRefOrderByRevisionDesc(type, entityRef)) {
            if (stale.getRevision() >= newRevision) continue;
            if (stale.getStatus() != ModerationStatus.PENDING) continue;
            stale.setStatus(ModerationStatus.REJECTED);
            stale.setReasonCode("SUPERSEDED");
            stale.setDecidedBy("system");
            stale.setDecidedAt(LocalDateTime.now());
            // Applied and notified are both stamped so neither the sweeper's
            // unapplied scan nor the notifier ever touches it: the author is being
            // told about the NEW revision, not this abandoned one.
            stale.setAppliedAt(LocalDateTime.now());
            stale.setNotifiedAt(LocalDateTime.now());
            caseStore.save(stale);
        }
    }

    /**
     * Degraded mode: enforce the deny-list only, exactly as the four Cassandra
     * create paths did before this system existed — a hard hit rejects, a soft
     * flag publishes and drops a queue hit. No case row is written, because
     * without the model there is no verdict to explain or revisit.
     */
    private ModerationOutcome blocklistOnly(ModerationSubmission submission) {
        Map<String, FieldDecision> screened = screenBlocklist(submission);
        for (FieldDecision decision : screened.values()) {
            if (decision.verdict() == ModerationVerdict.REJECT) {
                platformKeywords.recordHit(submission.entityType().name(), submission.entityRef(),
                        submission.authorId(), decision.blocklistHit());
                return new ModerationOutcome(ModerationStatus.REJECTED, null, null, 0,
                        decision.blocklistHit(), ModerationOutcome.REASON_BLOCKLIST, null);
            }
        }
        recordSoftFlags(submission, screened);
        return ModerationOutcome.passthrough(ModerationOutcome.REASON_DISABLED);
    }

    private ModerationCase openCase(ModerationSubmission submission, ModeratedEntityType type) {
        LocalDateTime now = LocalDateTime.now();
        int revision = caseRepository
                .findFirstByEntityTypeAndEntityRefOrderByRevisionDesc(type, submission.entityRef())
                .map(previous -> previous.getRevision() + 1)
                .orElse(1);

        // Retire any still-open case for the same content. An edit re-submits the
        // unit, and the older case is holding the PREVIOUS text — leave it PENDING
        // and the worker or the sweeper will eventually settle it and hand its
        // stale verdict to the applier, publishing or burying the row on the
        // strength of wording that no longer exists.
        if (revision > 1) {
            supersedeOpenCases(type, submission.entityRef(), revision);
        }

        return ModerationCase.builder()
                .entityType(type)
                .entityRef(submission.entityRef())
                .parentRef(submission.parentRef())
                .authorId(submission.authorId())
                .status(ModerationStatus.PENDING)
                .submittedAt(now)
                .holdDeadline(now.plus(settings.holdCeiling(type)))
                .revision(revision)
                .attempts(0)
                .build();
    }

    /**
     * Runs the deny-list over each field independently.
     * {@code PlatformKeywordService.blockOrFlag} throws on a hard hit and returns
     * the term on a soft flag, so both outcomes are translated into a
     * {@link FieldDecision} here rather than propagating its exception — this
     * pipeline records the rejection before refusing.
     */
    /**
     * True when the text is long enough for the model's answer to mean anything.
     * Measured on artifact v4 (2026-09-01): 1–3-word inputs score as noise —
     * unseen English words collapse to one constant vector and short benign
     * Kurdish greetings score 0.99+, indistinguishable from real slurs. Below
     * the floor the blocklist is the only screen, which is exactly the §8.2
     * division of labour for short strings.
     */
    private boolean modelScorable(String text) {
        int floor = settings.minScorableWords();
        if (floor <= 0) return true;
        if (text == null || text.isBlank()) return false;
        return text.trim().split("\\s+").length >= floor;
    }

    private Map<String, FieldDecision> screenBlocklist(ModerationSubmission submission) {
        Map<String, FieldDecision> byField = new LinkedHashMap<>();
        for (ModerationTextField field : submission.textFields()) {
            try {
                String flagged = platformKeywords.blockOrFlag(field.text());
                if (flagged != null) {
                    byField.put(field.name(), FieldDecision.softFlagged(flagged));
                }
            } catch (BadRequestException hardBlock) {
                byField.put(field.name(), FieldDecision.hardBlocked(firstBlockTerm(field.text())));
            } catch (Exception infra) {
                // blockOrFlag is itself fail-open on infra errors; mirror that here
                // rather than blocking content on a Redis blip.
                log.debug("[MODERATION] blocklist screen skipped for field {}: {}",
                        field.name(), infra.getMessage());
            }
        }
        return byField;
    }

    private String firstBlockTerm(String text) {
        try {
            List<String> matches = platformKeywords.test(text);
            return matches.isEmpty() ? "blocked-term" : truncate(matches.get(0), 100);
        } catch (Exception ignored) {
            return "blocked-term";
        }
    }

    private Map<String, FieldDecision> scoreInline(ModerationSubmission submission,
                                                   ModeratedEntityType type,
                                                   Map<String, FieldDecision> blocklist,
                                                   Set<String> handled) {
        // fields that text moderation v2 replaced the scorer for are left out; they keep only the deny-list's soft flag
        List<ModerationTextField> fields = submission.textFields().stream().filter(f -> !handled.contains(f.name())).toList();
        List<ModerationInferenceClient.BatchItem> items = new ArrayList<>(fields.size());
        for (ModerationTextField field : fields) {
            // Sub-floor fields are never sent: the model emits noise below the
            // word floor (see ModerationProperties#minScorableWords) and scoring
            // noise against bands only manufactures false holds. The blocklist
            // decision for them is already in `blocklist` and still merges below;
            // absent from `items` → result==null → APPROVE.
            if (modelScorable(field.text())) {
                items.add(new ModerationInferenceClient.BatchItem(field.name(), field.text()));
            }
        }

        Duration budget = settings.inlineBudget(type);
        List<ScoreResult> results = inferenceClient.scoreBatch(items, budget);
        ModerationThresholds thresholds = settings.thresholds(type);

        Map<String, ScoreResult> byName = new LinkedHashMap<>();
        results.forEach(result -> byName.put(result.fieldId(), result));

        Map<String, FieldDecision> decisions = new LinkedHashMap<>();
        for (ModerationTextField field : fields) {
            ScoreResult result = byName.get(field.name());
            FieldDecision decision = result == null
                    ? FieldDecision.approved()
                    : decisionEngine.decide(result.scores(), thresholds);
            decisions.put(field.name(), decisionEngine.merge(decision, blocklist.get(field.name())));
        }
        for (ModerationTextField field : submission.textFields()) {
            if (handled.contains(field.name())) {
                decisions.put(field.name(), decisionEngine.merge(FieldDecision.approved(), blocklist.get(field.name())));
            }
        }
        return decisions;
    }

    private ModerationVerdict aggregate(Map<String, FieldDecision> decisions) {
        ModerationVerdict verdict = ModerationVerdict.APPROVE;
        for (FieldDecision decision : decisions.values()) {
            verdict = verdict.worstOf(decision.verdict());
        }
        return verdict;
    }

    /**
     * Terminal write for the inline path: persist every field with its text and
     * decision, stamp the verdict, log it, and notify the author when the answer
     * is anything other than "published".
     */
    private void settle(ModerationCase moderationCase, ModerationStatus status, String reasonCode,
                        String decidedBy, String modelVersion,
                        ModerationSubmission submission, Map<String, FieldDecision> decisions, Set<String> skipText) {
        persistFieldDecisions(moderationCase, submission, decisions, skipText);
        moderationCase.setModelVersion(modelVersion);
        settleCase(moderationCase, status, reasonCode, decidedBy);

        // The inline path publishes through the caller, not the applier — the
        // content row does not exist yet, so there is nothing left for an applier
        // to flip and the case is already fully applied.
        if (status.terminal()) {
            moderationCase.setAppliedAt(LocalDateTime.now());
        }
        caseStore.save(moderationCase);

        if (status != ModerationStatus.APPROVED) {
            notifier.notifyAuthor(moderationCase);
            moderationCase.setNotifiedAt(LocalDateTime.now());
            caseStore.save(moderationCase);
        }
    }

    private void finalizeStatusOnly(ModerationCase moderationCase, ModerationStatus status,
                                    String reasonCode, String decidedBy) {
        settleCase(moderationCase, status, reasonCode, decidedBy);
        moderationCase.setAppliedAt(status.terminal() ? LocalDateTime.now() : null);
        caseStore.save(moderationCase);
    }

    /** Stamps the verdict fields shared by every decision path. */
    private void settleCase(ModerationCase moderationCase, ModerationStatus status,
                            String reasonCode, String decidedBy) {
        moderationCase.setStatus(status);
        moderationCase.setReasonCode(reasonCode);
        moderationCase.setDecidedBy(decidedBy);
        moderationCase.setDecidedAt(LocalDateTime.now());

        // Roll the worst field up to the case so the queue can sort by risk
        // without joining the fields table. A case that came from a queue query
        // carries no fields yet — fetch them, the roll-up must see the real scores.
        caseStore.loadFields(moderationCase);
        String topLabel = null;
        double topScore = 0;
        String blocklistHit = null;
        for (ModerationCaseField field : moderationCase.getFields()) {
            if (field.getMaxScore() != null && field.getMaxScore() > topScore) {
                topScore = field.getMaxScore();
                topLabel = field.getMaxLabel();
            }
            if (blocklistHit == null) blocklistHit = field.getBlocklistHit();
        }
        moderationCase.setMaxLabel(topLabel);
        moderationCase.setMaxScore(topScore);
        moderationCase.setBlocklistHit(blocklistHit);

        recordDecision(moderationCase);
    }

    /**
     * Writes the durable, human-readable decision row. Reuses the existing
     * {@code moderation_decisions} table so automated verdicts sit in the same
     * audit trail as admin takedowns — the roadmap's §9 {@code moderation_audit_log}
     * with no second, parallel log to reconcile.
     */
    private void recordDecision(ModerationCase moderationCase) {
        try {
            String action = switch (moderationCase.getStatus()) {
                case APPROVED -> "AUTO_APPROVED";
                case REJECTED -> "AUTO_REJECTED";
                case IN_REVIEW -> "SENT_TO_REVIEW";
                case PENDING -> "HELD";
            };
            if (ModerationOutcome.REASON_ADMIN.equals(moderationCase.getReasonCode())) {
                action = moderationCase.getStatus() == ModerationStatus.APPROVED
                        ? "ADMIN_MODERATION_APPROVE" : "ADMIN_MODERATION_REJECT";
            }
            String metadata = "%s label=%s score=%.4f model=%s%s".formatted(
                    moderationCase.getReasonCode(),
                    moderationCase.getMaxLabel(),
                    moderationCase.getMaxScore() == null ? 0 : moderationCase.getMaxScore(),
                    moderationCase.getModelVersion(),
                    moderationCase.isSlaBreached() ? " sla=breached" : "");
            moderationRecorder.decision(moderationCase.getEntityType().name(),
                    moderationCase.getEntityRef(), action,
                    moderationCase.getReason(), null, metadata);
        } catch (Exception ex) {
            log.warn("[MODERATION] decision log write failed for case {}: {}",
                    moderationCase.getId(), ex.getMessage());
        }
    }

    private void persistFields(ModerationCase moderationCase, ModerationSubmission submission,
                               Map<String, FieldDecision> blocklist, Set<String> skipText) {
        if (!moderationCase.getFields().isEmpty()) return;
        for (ModerationTextField field : submission.textFields()) {
            if (skipText.contains(field.name())) continue;                    // v2 never writes moderation_case_fields.text
            FieldDecision decision = blocklist.get(field.name());
            moderationCase.addField(ModerationCaseField.builder()
                    .fieldName(truncate(field.name(), 60))
                    .text(field.text())
                    .verdict(decision == null ? null : decision.verdict())
                    .blocklistHit(decision == null ? null : decision.blocklistHit())
                    .maxScore(0.0)
                    .build());
        }
    }

    /**
     * Stores each submitted field alongside what the engine said about it. The
     * text is kept verbatim: the review queue has to render what was actually
     * written even after the content row is hard-deleted or its Cassandra TTL
     * expires, which is exactly when a moderator most needs to see it.
     */
    private void persistFieldDecisions(ModerationCase moderationCase,
                                       ModerationSubmission submission,
                                       Map<String, FieldDecision> decisions,
                                       Set<String> skipText) {
        if (!moderationCase.getFields().isEmpty()) return;
        for (ModerationTextField submitted : submission.textFields()) {
            if (skipText.contains(submitted.name())) continue;                // v2 never writes moderation_case_fields.text
            ModerationCaseField field = ModerationCaseField.builder()
                    .fieldName(truncate(submitted.name(), 60))
                    .text(submitted.text())
                    .maxScore(0.0)
                    .build();
            moderationCase.addField(field);
            FieldDecision decision = decisions.get(submitted.name());
            if (decision != null) {
                writeFieldDecision(field, decision);
            }
        }
    }

    private void writeFieldDecision(ModerationCaseField field, FieldDecision decision) {
        field.setVerdict(decision.verdict());
        field.setMaxLabel(decision.topLabel() == null ? null : decision.topLabel().wire());
        field.setMaxScore(decision.topScore());
        if (decision.blocklistHit() != null) {
            field.setBlocklistHit(truncate(decision.blocklistHit(), 100));
        }
        field.setScoresJson(toJson(decision.scores()));
        field.setDirty(true);
    }

    private void recordSoftFlags(ModerationSubmission submission, Map<String, FieldDecision> blocklist) {
        blocklist.values().stream()
                .filter(decision -> decision.blocklistHit() != null)
                .findFirst()
                .ifPresent(decision -> platformKeywords.recordHit(
                        submission.entityType().name(), submission.entityRef(),
                        submission.authorId(), decision.blocklistHit()));
    }

    private ModerationOutcome toOutcome(ModerationCase moderationCase) {
        return new ModerationOutcome(
                moderationCase.getStatus(),
                moderationCase.getId(),
                moderationCase.getMaxLabel(),
                moderationCase.getMaxScore() == null ? 0 : moderationCase.getMaxScore(),
                moderationCase.getBlocklistHit(),
                moderationCase.getReasonCode(),
                moderationCase.getHoldDeadline());
    }

    private String toJson(Map<ModerationLabel, Double> scores) {
        if (scores == null || scores.isEmpty()) return null;
        Map<String, Double> wire = new LinkedHashMap<>();
        scores.forEach((label, value) -> wire.put(label.wire(), value));
        try {
            return objectMapper.writeValueAsString(wire);
        } catch (Exception ex) {
            return null;
        }
    }

    private static String truncate(String value, int max) {
        if (value == null) return null;
        return value.length() <= max ? value : value.substring(0, max);
    }

    /** Exposed for the ops board: how many attempts the worker makes before giving up. */
    public int maxWorkerAttempts() {
        return Math.max(2, properties.getInference().getMaxAttempts() + 2);
    }
}
