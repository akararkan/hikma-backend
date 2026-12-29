package ak.dev.nibras.app.moderation.workflow;

import ak.dev.nibras.app.common.exception.BadRequestException;
import ak.dev.nibras.app.common.exception.ConflictException;
import ak.dev.nibras.app.common.exception.ForbiddenException;
import ak.dev.nibras.app.media.config.MediaProperties;
import ak.dev.nibras.app.media.enums.MediaKind;
import ak.dev.nibras.app.media.enums.MediaSurface;
import ak.dev.nibras.app.media.event.MediaEventPublisher;
import ak.dev.nibras.app.media.repository.MediaAssetRepository;
import ak.dev.nibras.app.moderation.repository.ModerationCaseRepository;
import ak.dev.nibras.app.moderation.safety.Category;
import ak.dev.nibras.app.moderation.safety.ExecutionPlan;
import ak.dev.nibras.app.moderation.safety.FusionDecision;
import ak.dev.nibras.app.moderation.safety.MediaHoldService;
import ak.dev.nibras.app.moderation.safety.MediaModerationStore;
import ak.dev.nibras.app.moderation.safety.Outcome;
import ak.dev.nibras.app.moderation.safety.ReviewPriority;
import ak.dev.nibras.app.moderation.safety.SafetyRetryException;
import ak.dev.nibras.app.moderation.safety.SafetyReviewService;
import ak.dev.nibras.app.moderation.safety.SafetyScanService;
import ak.dev.nibras.app.moderation.safety.ShieldGemmaProperties;
import ak.dev.nibras.app.moderation.workflow.WorkflowDecisionService.Actor;
import ak.dev.nibras.app.user.service.NotificationService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/**
 * The whole workflow end to end with REAL stores (local Postgres, rolled back) and scripted scorers — the acceptance
 * criteria of the spec image, one test each: no public URL before approval, retry/review path, audited overrides,
 * outbox crash-safety, duplicate delivery, malware, failures never approve, OFF/SHADOW leave visibility alone.
 * No image or video is involved anywhere: the model layer is a stub that returns a configured decision.
 */
class WorkflowFlowIT extends WorkflowDbSupport {

    WorkflowProperties props;
    MediaModerationStore mm;
    MediaHoldService holds;
    SafetyScanService safety;
    SafetyReviewService review;
    NotificationService notifications;
    PostPublicationGate postGate;
    WorkflowDownstream downstream;
    WorkflowSourceReader reader;
    MalwareScanService malware;
    ModerationWorkflowService workflow;
    WorkflowScanService scanner;
    WorkflowDecisionService decisions;
    WorkflowOutboxRelay relay;

    final UUID owner = UUID.randomUUID();
    final UUID id = UUID.randomUUID();
    final Actor mod = new Actor(UUID.randomUUID(), "moderator1", false);
    final List<byte[]> published = new ArrayList<>();
    byte[] storedBytes = "harmless file".getBytes(StandardCharsets.UTF_8);

    @BeforeEach
    void wire() {
        props = enforcing();
        build();
    }

    /** Rebuilds the object graph for the current {@link #props} (tests change the mode). */
    void build() {
        mm = new MediaModerationStore(jdbc, MAPPER);
        ShieldGemmaProperties sg = new ShieldGemmaProperties();          // second-opinion layer off: the workflow works alone
        holds = new MediaHoldService(sg, mm, 0);
        holds.attachWorkflow(props, store);
        safety = mock(SafetyScanService.class);
        review = mock(SafetyReviewService.class);
        when(review.fileCase(any(), any(), any(), any(), any(), any(), any())).thenReturn(UUID.randomUUID());
        notifications = mock(NotificationService.class);
        postGate = mock(PostPublicationGate.class);
        downstream = new WorkflowDownstream(props, holds, postGate, notifications);
        reader = mock(WorkflowSourceReader.class);
        when(reader.open(any())).thenAnswer(i -> Optional.of(new WorkflowSourceReader.Source(new ByteArrayInputStream(storedBytes), "media/x")));
        malware = new MalwareScanService(props);
        MediaAssetRepository assets = mock(MediaAssetRepository.class);
        workflow = new ModerationWorkflowService(props, store, holds, assets, new MediaProperties(), meters, passthroughTm);
        scanner = new WorkflowScanService(props, store, mm, safety, review, reader, malware, downstream, meters);
        decisions = new WorkflowDecisionService(props, store, downstream, mock(ModerationCaseRepository.class), meters);
        relay = new WorkflowOutboxRelay(store, props, null, passthroughTm, meters);
        relay.useSender((key, body) -> published.add(body));
    }

    // ── helpers ──────────────────────────────────────────────────────────

    boolean intake() { return workflow.intake(id, owner, MediaSurface.POST_MEDIA, MediaKind.IMAGE, null); }

    static FusionDecision decision(Outcome o, String rule, Boolean agree, Category... cats) {
        return new FusionDecision(o, o == Outcome.APPROVED ? ReviewPriority.NORMAL : ReviewPriority.HIGH, List.of(), List.of(cats), agree, false, rule, List.of("test"), 1);
    }

    void scripted(Outcome o, String rule, Boolean agree, Category... cats) {
        reset(safety);
        when(safety.evaluate(any(), anyBoolean())).thenAnswer(inv -> new SafetyScanService.ScanOutcome(inv.getArgument(0),
                new ExecutionPlan(false, false, true, false, "TEST"), decision(o, rule, agree, cats), Map.of(Category.SEXUAL, 0.91), 0.88,
                "first:image-scorer-v1", Map.of("kind", "image"), false));
    }

    WorkflowScanMessage msg(int v) { return new WorkflowScanMessage(id, v, false); }

    WorkflowStore.WRow row() { return store.find(id).orElseThrow(); }

    // ── the acceptance criteria ──────────────────────────────────────────

    @Test
    void anUploadIsPrivateTheMomentItExistsAndStaysSoUntilApproved() {
        assertTrue(intake());
        assertFalse(intake(), "a second intake is a no-op");
        WorkflowStore.WRow r = row();
        assertEquals(WorkflowStatus.PENDING_SCAN, r.status());
        assertTrue(holds.isAssetBlocked(id), "no public URL before approval");
        assertTrue(holds.isBlocked("media/" + id + "/jpeg_1080.jpg"), "the proxy key is refused");
        assertTrue(holds.isBlocked("images/" + id + "/v1/medium.avif"));
        assertFalse(workflow.status(id).isPublic());
        assertEquals(1, count("moderation_jobs", id), "one job");
        assertEquals(1, count("moderation_outbox", id), "one outbox event, written with the status");
        assertEquals(List.of("INTAKE"), actions(id));
    }

    @Test
    void anApprovedAssetBecomesPublicAndEverythingIsAudited() {
        intake();
        scripted(Outcome.APPROVED, "S1_BOTH_LOW", true);
        assertEquals(WorkflowScanService.Result.PROCESSED, scanner.process(msg(1)));
        assertEquals(WorkflowStatus.APPROVED, row().status());
        assertEquals("APPROVED", row().state());
        assertFalse(holds.isAssetBlocked(id), "public once approved");
        assertTrue(workflow.status(id).isPublic());
        assertEquals("DONE", store.job(id, 1).orElseThrow().status());
        assertEquals(List.of("INTAKE", "SCAN_STARTED", "AUTO_APPROVE"), actions(id));
        var auto = store.timeline(id).get(2);
        assertEquals("first:image-scorer-v1", auto.modelVersion(), "model version is stored");
        assertEquals(1, auto.thresholdVersion(), "threshold (fusion) version is stored");
        assertTrue(auto.scores().contains("first.sexual"), "scores are stored");
        verify(postGate).onAssetApproved(id);                          // posts waiting for this asset are released
        verify(notifications, never()).sendSystemNotification(any(), anyString(), anyString());   // a clean approval is not news
    }

    @Test
    void reviewStaysPrivateUntilAModeratorApprovesWithAReason() {
        intake();
        scripted(Outcome.REVIEW_REQUIRED, "S5_DISAGREE", false, Category.SEXUAL);
        scanner.process(msg(1));
        assertEquals(WorkflowStatus.REVIEW, row().status());
        assertEquals("HELD", row().state());
        assertTrue(holds.isAssetBlocked(id), "REVIEW is private");
        verify(review, times(1)).fileCase(eq(id), eq(owner), anyString(), any(), any(), any(), any());   // it reaches the moderator queue
        verify(notifications).sendSystemNotification(eq(owner), eq(WorkflowDownstream.TITLE_REVIEW), anyString());
        int v = row().revision();

        assertThrows(BadRequestException.class, () -> decisions.decide(id, "APPROVE", "ok", v, mod), "a reason is mandatory");
        assertThrows(BadRequestException.class, () -> decisions.decide(id, "APPROVE", "looks fine to me", null, mod), "the version is mandatory");
        assertThrows(ConflictException.class, () -> decisions.decide(id, "APPROVE", "looks fine to me", v - 1, mod), "optimistic lock");
        assertEquals(WorkflowStatus.REVIEW, row().status(), "nothing changed by the failed attempts");

        var res = decisions.decide(id, "APPROVE", "historical photograph, no policy issue", v, mod);
        assertTrue(res.changed());
        assertEquals(WorkflowStatus.APPROVED, row().status());
        assertFalse(holds.isAssetBlocked(id));
        var last = store.timeline(id).get(store.timeline(id).size() - 1);
        assertEquals("MANUAL_APPROVE", last.action());
        assertEquals("historical photograph, no policy issue", last.reason());
        assertEquals("moderator1", last.actor());
        assertEquals("REVIEWER", last.actorType());

        int actionsBefore = store.timeline(id).size();
        var again = decisions.decide(id, "APPROVE", "double click by accident", v, mod);      // idempotent, even with the old version
        assertFalse(again.changed());
        assertEquals(actionsBefore, store.timeline(id).size(), "a repeated decision writes nothing");
        verify(postGate, times(1)).onAssetApproved(id);
    }

    @Test
    void aRejectionRestrictsNotifiesGenericallyAndCanBeAppealedAndOverturned() {
        intake();
        scripted(Outcome.REJECTED, "S9_BOTH_VERY_HIGH", true, Category.SEXUAL);
        scanner.process(msg(1));
        assertEquals(WorkflowStatus.REJECTED, row().status());
        assertTrue(holds.isAssetBlocked(id));
        assertNotNull(row().purgeAfter(), "restricted now, deleted only after the retention");
        assertEquals("POLICY_VIOLATION", workflow.status(id).publicReason());
        ArgumentCaptor<String> body = ArgumentCaptor.forClass(String.class);
        verify(notifications).sendSystemNotification(eq(owner), eq(WorkflowDownstream.TITLE_REJECTED), body.capture());
        String text = body.getValue().toLowerCase();
        assertFalse(text.contains("0.9") || text.contains("nsfw") || text.contains("sexual") || text.contains("score"), "the owner never sees scores or categories");
        verify(postGate).onAssetRejected(id);
        assertTrue(workflow.status(id).canAppeal());

        assertThrows(ForbiddenException.class, () -> workflow.openAppeal(UUID.randomUUID(), id, "this is not mine but I appeal"));
        assertThrows(BadRequestException.class, () -> workflow.openAppeal(owner, id, "x"), "an appeal needs a few words");
        var st = workflow.openAppeal(owner, id, "This is a museum photograph, please check again.");
        assertEquals("OPEN", st.appealStatus());
        assertThrows(BadRequestException.class, () -> workflow.openAppeal(owner, id, "and again and again"), "one appeal per decision");

        var res = decisions.decide(id, "APPROVE", "appeal reviewed: legitimate historical material", row().revision(), mod);
        assertEquals(WorkflowStatus.APPROVED, res.status());
        assertEquals("OVERTURNED", res.appealStatus());
        assertFalse(holds.isAssetBlocked(id), "an overturned rejection is public again");
        assertNull(row().purgeAfter());
        assertEquals(List.of("INTAKE", "SCAN_STARTED", "AUTO_REJECT", "APPEAL_OPENED", "MANUAL_APPROVE", "APPEAL_OVERTURNED"), actions(id));
        assertTrue(store.timeline(id).get(4).detail().contains("\"override\": true"), "contradicting the standing decision is recorded as an override");
        verify(postGate, times(1)).onAssetApproved(id);

        // the measured false-positive view sees it
        var outcome = jdbc.queryForMap("SELECT overturned, confirmed, auto_status FROM moderation_decision_outcomes WHERE asset_id = :a", Map.of("a", id));
        assertEquals(true, outcome.get("overturned"));
        assertEquals("REJECTED", outcome.get("auto_status"));
    }

    @Test
    void anUpheldAppealKeepsTheFileRestricted() {
        intake();
        scripted(Outcome.REJECTED, "S9", true, Category.SEXUAL);
        scanner.process(msg(1));
        workflow.openAppeal(owner, id, "please review once more, thank you");
        var res = decisions.decide(id, "REJECT", "confirmed after appeal: policy violation", row().revision(), mod);
        assertEquals("UPHELD", res.appealStatus());
        assertEquals(WorkflowStatus.REJECTED, row().status());
        assertTrue(holds.isAssetBlocked(id));
        assertFalse(workflow.status(id).canAppeal(), "the appeal is used up");
    }

    // ── failure / retry ──────────────────────────────────────────────────

    @Test
    void aFailingScanRetriesWithBackoffThenStaysPrivateAsScanFailedAndNeverApproves() {
        intake();
        when(safety.evaluate(any(), anyBoolean())).thenThrow(new SafetyRetryException("the scorer is down", 0, null));
        assertEquals(WorkflowScanService.Result.RETRY_SCHEDULED, scanner.process(msg(1)));
        assertEquals(WorkflowStatus.PENDING_SCAN, row().status());
        assertTrue(holds.isAssetBlocked(id), "private while retrying");
        assertEquals("QUEUED", store.job(id, 1).orElseThrow().status());
        assertEquals(2, count("moderation_outbox", id), "the retry is a NEW outbox row with a future time");
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM moderation_outbox WHERE aggregate_id = :a AND sent_at IS NULL AND available_at <= now()", Map.of("a", id), Long.class) - 1,
                "exactly the original row is due; the retry waits for its back-off");

        // the back-off elapses; the relay publishes the retry; the second attempt is the last
        jdbc.getJdbcTemplate().update("UPDATE moderation_outbox SET available_at = now() WHERE aggregate_id = ?", id);
        assertEquals(2, relay.relayOnce());
        assertEquals(WorkflowScanService.Result.FAILED, scanner.process(msg(1)));
        assertEquals(WorkflowStatus.SCAN_FAILED, row().status());
        assertEquals("PENDING", row().state(), "SCAN_FAILED is private");
        assertTrue(holds.isAssetBlocked(id));
        assertEquals("SCAN_UNAVAILABLE", workflow.status(id).publicReason());
        assertEquals("FAILED", store.job(id, 1).orElseThrow().status());
        assertEquals(List.of("INTAKE", "SCAN_STARTED", "SCAN_RETRY", "SCAN_STARTED", "SCAN_FAILED"), actions(id), "each attempt is recorded");
        assertFalse(actions(id).contains("AUTO_APPROVE"));
        assertTrue(meters.get("moderation.workflow.scan_failed").counter().count() >= 1, "the alert metric moved");
    }

    @Test
    void anOperatorCanRetryAScanFailedAssetAndOnlyARealScanApprovesIt() {
        intake();
        when(safety.evaluate(any(), anyBoolean())).thenThrow(new IllegalStateException("boom"));
        scanner.process(msg(1));
        jdbc.getJdbcTemplate().update("UPDATE moderation_outbox SET available_at = now() WHERE aggregate_id = ?", id);
        scanner.process(msg(1));
        assertEquals(WorkflowStatus.SCAN_FAILED, row().status());

        var r = decisions.retryScan(id, "scorer restored", row().revision(), mod);
        assertTrue(r.changed());
        assertEquals(WorkflowStatus.PENDING_SCAN, row().status());
        assertEquals(2, row().jobVersion());
        assertTrue(holds.isAssetBlocked(id), "still private during the retry");
        assertEquals(WorkflowScanService.Result.SKIPPED, scanner.process(msg(1)), "the old job's message is superseded");

        scripted(Outcome.APPROVED, "S1", true);
        assertEquals(WorkflowScanService.Result.PROCESSED, scanner.process(msg(2)));
        assertEquals(WorkflowStatus.APPROVED, row().status(), "approved by a real successful scan");
        assertTrue(actions(id).contains("RETRY_SCAN"));
    }

    @Test
    void theManualFallbackForAScanFailedAssetIsAnAuditedModeratorDecision() {
        intake();
        when(safety.evaluate(any(), anyBoolean())).thenThrow(new IllegalStateException("boom"));
        scanner.process(msg(1));
        jdbc.getJdbcTemplate().update("UPDATE moderation_outbox SET available_at = now() WHERE aggregate_id = ?", id);
        scanner.process(msg(1));
        assertEquals(WorkflowStatus.SCAN_FAILED, row().status());
        assertThrows(BadRequestException.class, () -> decisions.decide(id, "REJECT", "  ", row().revision(), mod));
        decisions.decide(id, "REJECT", "inspected manually: not acceptable", row().revision(), mod);
        assertEquals(WorkflowStatus.REJECTED, row().status());
        assertEquals("MANUAL_REJECT", store.timeline(id).get(store.timeline(id).size() - 1).action());
    }

    @Test
    void theFirstModelBeingDownIsAScanFailureNotAVerdict() {
        intake();
        when(safety.evaluate(any(), anyBoolean())).thenAnswer(inv -> new SafetyScanService.ScanOutcome(inv.getArgument(0),
                new ExecutionPlan(false, false, true, false, "T"), decision(Outcome.REVIEW_REQUIRED, "NO_SCORE", null), null, null, "first:?", Map.of(), true));
        assertEquals(WorkflowScanService.Result.RETRY_SCHEDULED, scanner.process(msg(1)));
        assertEquals(WorkflowStatus.PENDING_SCAN, row().status());
        assertFalse(actions(id).contains("AUTO_REVIEW"), "no decision was recorded for a scan that did not happen");
    }

    @Test
    void aPersonWhoDecidesWhileTheScanRunsWins() {
        intake();
        when(safety.evaluate(any(), anyBoolean())).thenAnswer(inv -> {
            decisions.decide(id, "REJECT", "taken down by an administrator", row().revision(), mod);      // lands mid-scan
            return new SafetyScanService.ScanOutcome(inv.getArgument(0), new ExecutionPlan(false, false, true, false, "T"),
                    decision(Outcome.APPROVED, "S1", true), null, 0.01, "first:v", Map.of(), false);
        });
        scanner.process(msg(1));
        assertEquals(WorkflowStatus.REJECTED, row().status(), "the automatic result is discarded, not applied over a person's decision");
        assertTrue(holds.isAssetBlocked(id));
        assertFalse(actions(id).contains("AUTO_APPROVE"));
    }

    // ── outbox / idempotent delivery ─────────────────────────────────────

    @Test
    void aCrashBetweenCommitAndPublishLosesNothingAndADuplicateRunsOnce() throws Exception {
        intake();
        relay.useSender((key, body) -> { throw new java.io.IOException("broker down"); });
        assertEquals(0, relay.relayOnce(), "nothing published");
        assertTrue(store.hasUnsentScan(id, 1), "the event is still in the outbox — the job is not lost");
        assertEquals(1, jdbc.queryForObject("SELECT attempts FROM moderation_outbox WHERE aggregate_id = :a", Map.of("a", id), Integer.class), "the failure is counted");
        assertEquals(0, relay.relayOnce(), "backed off: not retried in the same instant");

        jdbc.getJdbcTemplate().update("UPDATE moderation_outbox SET available_at = now() WHERE aggregate_id = ?", id);
        relay.useSender((key, body) -> published.add(body));
        assertEquals(1, relay.relayOnce(), "recovered: published after the broker is back");
        assertEquals(0, relay.relayOnce(), "and only once");
        assertFalse(store.hasUnsentScan(id, 1));

        WorkflowScanMessage delivered = MAPPER.readValue(published.get(0), WorkflowScanMessage.class);
        scripted(Outcome.APPROVED, "S1", true);
        assertEquals(WorkflowScanService.Result.PROCESSED, scanner.process(delivered));
        assertEquals(WorkflowScanService.Result.DUPLICATE, scanner.process(delivered), "the broker delivered it twice");
        verify(safety, times(1)).evaluate(any(), anyBoolean());
        assertEquals(1, actions(id).stream().filter("AUTO_APPROVE"::equals).count());
    }

    @Test
    void theSweeperRecoversACrashedWorkerAndALostMessage() {
        intake();
        assertTrue(store.claimJob(id, 1, "dead-worker", 15));
        jdbc.getJdbcTemplate().update("UPDATE moderation_jobs SET claimed_at = now() - interval '3 hours' WHERE asset_id = ?", id);
        jdbc.getJdbcTemplate().update("UPDATE moderation_outbox SET sent_at = now() WHERE aggregate_id = ?", id);   // its message was consumed by the dead worker
        WorkflowSweeper sweeper = new WorkflowSweeper(props, store, workflow, postGate, mock(MediaEventPublisher.class), meters);
        assertTrue(sweeper.requeueStuck() >= 1);
        assertEquals("QUEUED", store.job(id, 1).orElseThrow().status());
        assertTrue(store.hasUnsentScan(id, 1), "re-queued through the outbox");
        assertTrue(actions(id).contains("SCAN_RECOVERED"));

        // a QUEUED job whose message was lost (no unsent outbox row) is re-queued once it is stale
        UUID lost = UUID.randomUUID();
        store.enrol(lost, owner, "post-media", "IMAGE", true, null, "WF_TEST");
        store.ensureJob(lost, 1, "IMAGE");
        jdbc.getJdbcTemplate().update("UPDATE moderation_jobs SET created_at = now() - interval '2 hours' WHERE asset_id = ?", lost);
        sweeper.requeueStuck();
        assertTrue(store.hasUnsentScan(lost, 1));
    }

    // ── malware (step 01) ────────────────────────────────────────────────

    @Test
    void anInfectedFileIsRejectedBeforeAnyModelSeesIt() throws Exception {
        try (var clamd = new ClamdMalwareScannerTest.FakeClamd()) {
            props.getMalware().setEnabled(true);
            props.getMalware().setPort(clamd.port());
            storedBytes = ClamdMalwareScannerTest.EICAR.getBytes(StandardCharsets.US_ASCII);
            intake();
            scanner.process(msg(1));
            assertEquals(WorkflowStatus.REJECTED, row().status());
            assertEquals("UNSAFE_FILE", workflow.status(id).publicReason());
            assertTrue(holds.isAssetBlocked(id));
            verify(safety, never()).evaluate(any(), anyBoolean());
            var auto = store.timeline(id).get(store.timeline(id).size() - 1);
            assertEquals("AUTO_REJECT", auto.action());
            assertTrue(auto.scores().contains("Eicar-Test-Signature"));
        }
    }

    @Test
    void aCleanFileProceedsToTheModels() throws Exception {
        try (var clamd = new ClamdMalwareScannerTest.FakeClamd()) {
            props.getMalware().setEnabled(true);
            props.getMalware().setPort(clamd.port());
            intake();
            scripted(Outcome.APPROVED, "S1", true);
            scanner.process(msg(1));
            assertEquals(WorkflowStatus.APPROVED, row().status());
            verify(safety, times(1)).evaluate(any(), anyBoolean());
        }
    }

    @Test
    void anUnreachableScannerIsAScanFailureNeverAnApproval() throws Exception {
        try (java.net.ServerSocket s = new java.net.ServerSocket(0)) { props.getMalware().setPort(s.getLocalPort()); }
        props.getMalware().setEnabled(true);
        props.getMalware().setConnectTimeoutMs(200);
        intake();
        scripted(Outcome.APPROVED, "S1", true);
        assertEquals(WorkflowScanService.Result.RETRY_SCHEDULED, scanner.process(msg(1)));
        jdbc.getJdbcTemplate().update("UPDATE moderation_outbox SET available_at = now() WHERE aggregate_id = ?", id);
        assertEquals(WorkflowScanService.Result.FAILED, scanner.process(msg(1)));
        assertEquals(WorkflowStatus.SCAN_FAILED, row().status());
        assertTrue(holds.isAssetBlocked(id));
        verify(safety, never()).evaluate(any(), anyBoolean());
    }

    @Test
    void malwareCanBeConfiguredToGoToAModeratorInstead() throws Exception {
        try (var clamd = new ClamdMalwareScannerTest.FakeClamd()) {
            props.getMalware().setEnabled(true);
            props.getMalware().setPort(clamd.port());
            props.getMalware().setOnInfected("REVIEW");
            storedBytes = ClamdMalwareScannerTest.EICAR.getBytes(StandardCharsets.US_ASCII);
            intake();
            scanner.process(msg(1));
            assertEquals(WorkflowStatus.REVIEW, row().status());
        }
    }

    @Test
    void audioAndDocumentsHaveNothingToLookAtButAreStillScannedForMalware() {
        UUID doc = UUID.randomUUID();
        assertTrue(workflow.intake(doc, owner, MediaSurface.DOCUMENT, MediaKind.FILE, null));
        assertTrue(holds.isAssetBlocked(doc));
        assertEquals(WorkflowScanService.Result.PROCESSED, scanner.process(new WorkflowScanMessage(doc, 1, false)));
        assertEquals(WorkflowStatus.APPROVED, store.find(doc).orElseThrow().status());
        verify(safety, never()).evaluate(any(), anyBoolean());
        assertTrue(store.timeline(doc).stream().anyMatch(a -> a.reason() != null && a.reason().contains("NO_VISUAL_SCAN")));
    }

    // ── OFF / SHADOW ─────────────────────────────────────────────────────

    @Test
    void offChangesNothing() {
        props.setMode(WorkflowMode.OFF);
        build();
        assertFalse(intake());
        assertTrue(store.find(id).isEmpty(), "no row");
        assertEquals(0, count("moderation_outbox", id));
        assertFalse(holds.isAssetBlocked(id));
        assertEquals(WorkflowScanService.Result.SKIPPED, scanner.process(msg(1)));
    }

    @Test
    void shadowRecordsEverythingButHidesAndNotifiesNothing() {
        props.setMode(WorkflowMode.SHADOW);
        build();
        assertTrue(intake());
        assertFalse(row().enforcing());
        assertFalse(holds.isAssetBlocked(id), "SHADOW never hides a file, not even while it is waiting for its scan");
        assertTrue(workflow.status(id).isPublic());
        scripted(Outcome.REVIEW_REQUIRED, "S5", false, Category.SEXUAL);
        scanner.process(msg(1));
        assertEquals(WorkflowStatus.REVIEW, row().status(), "the would-be decision is recorded…");
        assertFalse(holds.isAssetBlocked(id), "…but changes nothing");
        verify(review, never()).fileCase(any(), any(), any(), any(), any(), any(), any());
        verify(notifications, never()).sendSystemNotification(any(), anyString(), anyString());
        verify(postGate, never()).onAssetRejected(any());
        assertTrue(actions(id).contains("AUTO_REVIEW"));
    }

    @Test
    void flippingEnforceBackToOffReleasesEveryHold() {
        intake();
        assertTrue(holds.isAssetBlocked(id));
        props.setMode(WorkflowMode.OFF);
        assertFalse(holds.isAssetBlocked(id), "rollback is a flag flip");
        assertFalse(holds.isBlocked("media/" + id + "/x.jpg"));
    }

    @Test
    void anAssetTheWorkflowNeverSawIsPrivateWhenNewAndPublicWhenLegacy() {
        UUID unknown = UUID.randomUUID();
        assertFalse(holds.isAssetBlocked(unknown), "an id that is not even an asset is not ours to hide");
        // the grandfather rule itself (pure) is unit-tested in WorkflowModelTest; here: the hold uses the stores' answer
        MediaModerationStore mmStub = mock(MediaModerationStore.class);
        WorkflowStore wfStub = mock(WorkflowStore.class);
        when(mmStub.blockInfo(unknown)).thenReturn(Optional.empty());
        when(wfStub.isNewUnenrolled(eq(unknown), any())).thenReturn(true);
        MediaHoldService h = new MediaHoldService(new ShieldGemmaProperties(), mmStub, 0);
        h.attachWorkflow(props, wfStub);
        assertTrue(h.isAssetBlocked(unknown), "new and never enrolled ⇒ private (fail closed)");
        when(wfStub.isNewUnenrolled(eq(unknown), any())).thenReturn(false);
        assertFalse(h.isAssetBlocked(unknown), "legacy ⇒ public as it always was");
    }

    @Test
    void theStatusViewNeverExposesScores() {
        intake();
        scripted(Outcome.REVIEW_REQUIRED, "S5", false, Category.SEXUAL);
        scanner.process(msg(1));
        String json = workflow.status(id).toMap().toString().toLowerCase();
        assertFalse(json.contains("0.88") || json.contains("0.91") || json.contains("sexual") || json.contains("score") || json.contains("first:"), json);
        assertEquals("UNDER_REVIEW", workflow.status(id).publicReason());
    }
}
