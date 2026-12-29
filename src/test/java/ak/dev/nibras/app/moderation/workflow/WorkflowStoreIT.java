package ak.dev.nibras.app.moderation.workflow;

import ak.dev.nibras.app.moderation.safety.ExecutionPlan;
import ak.dev.nibras.app.moderation.safety.MediaModerationStore;
import ak.dev.nibras.app.moderation.safety.SafetyMode;
import org.junit.jupiter.api.Test;

import java.time.OffsetDateTime;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/** The SQL of migration 013, against the local database in a rolled-back transaction. */
class WorkflowStoreIT extends WorkflowDbSupport {

    final UUID id = UUID.randomUUID();
    final UUID owner = UUID.randomUUID();

    private boolean enrol(boolean enforcing) { return store.enrol(id, owner, "post-media", "IMAGE", enforcing, 0.1, "WF_TEST"); }

    @Test
    void enrolmentIsIdempotentPrivateAndReadable() {
        assertTrue(enrol(true));
        assertFalse(enrol(true), "a second enrolment changes nothing");
        var r = store.find(id).orElseThrow();
        assertTrue(r.workflow());
        assertEquals(WorkflowStatus.PENDING_SCAN, r.status());
        assertEquals("PENDING", r.state());
        assertTrue(r.enforcing());
        assertEquals("NONE", r.appealStatus());
        var info = new MediaModerationStore(jdbc, MAPPER).blockInfo(id).orElseThrow();
        assertTrue(info.enforcing() && info.holdRequired(), "the proxy's own lookup sees a hold");
    }

    @Test
    void anUndecidedSecondOpinionRowIsAdoptedButADecidedOneIsNot() {
        MediaModerationStore mm = new MediaModerationStore(jdbc, MAPPER);
        mm.insertIfAbsent(id, owner, "avatar", "IMAGE", SafetyMode.SHADOW, false, false, false, null, new ExecutionPlan(true, false, false, false, "T"));
        assertTrue(enrol(true), "an undecided row from the second-opinion layer is adopted by the workflow");
        assertTrue(store.find(id).orElseThrow().workflow());

        UUID other = UUID.randomUUID();
        mm.insertIfAbsent(other, owner, "avatar", "IMAGE", SafetyMode.SHADOW, false, false, false, null, new ExecutionPlan(true, false, false, false, "T"));
        mm.setState(other, "APPROVED", "someone");
        assertFalse(store.enrol(other, owner, "avatar", "IMAGE", true, null, "WF_TEST"), "never overwrite a standing decision");
    }

    @Test
    void casIsGuardedByStatusAndRevisionAndMovesTheGateWithIt() {
        enrol(true);
        var v1 = store.find(id).orElseThrow();
        assertEquals(0, store.cas(id, EnumSet.of(WorkflowStatus.REVIEW), WorkflowStatus.APPROVED, null, "APPROVED", "x", "me", true, 30), "wrong from-status");
        assertEquals(0, store.cas(id, EnumSet.of(WorkflowStatus.PENDING_SCAN), WorkflowStatus.APPROVED, v1.revision() + 5, "APPROVED", "x", "me", true, 30), "stale revision");
        assertEquals(1, store.cas(id, EnumSet.of(WorkflowStatus.PENDING_SCAN), WorkflowStatus.REVIEW, v1.revision(), "UNDER_REVIEW", "model unsure", "system", false, 30));
        var r = store.find(id).orElseThrow();
        assertEquals(WorkflowStatus.REVIEW, r.status());
        assertEquals("HELD", r.state(), "REVIEW moves the proxy gate to HELD");
        assertEquals("UNDER_REVIEW", r.publicReason());
        assertEquals(v1.revision() + 1, r.revision());

        assertEquals(1, store.cas(id, EnumSet.of(WorkflowStatus.REVIEW), WorkflowStatus.REJECTED, null, "POLICY_VIOLATION", "confirmed", "mod", true, 30));
        r = store.find(id).orElseThrow();
        assertEquals("REJECTED", r.state());
        assertEquals("mod", r.decidedBy());
        assertNotNull(r.purgeAfter(), "a rejected file is purged after its retention");
        assertEquals(1, store.cas(id, EnumSet.of(WorkflowStatus.REJECTED), WorkflowStatus.APPROVED, null, "APPROVED", "overturned", "mod", true, 30));
        assertNull(store.find(id).orElseThrow().purgeAfter(), "approval cancels the purge");
    }

    @Test
    void jobClaimIsExactlyOnceAndAStaleClaimCanBeTakenOver() {
        enrol(true);
        store.ensureJob(id, 1, "IMAGE");
        store.ensureJob(id, 1, "IMAGE");     // idempotent
        assertEquals(1, count("moderation_jobs", id));
        assertTrue(store.claimJob(id, 1, "w1", 15));
        assertFalse(store.claimJob(id, 1, "w2", 15), "a duplicate delivery finds the job RUNNING");
        jdbc.getJdbcTemplate().update("UPDATE moderation_jobs SET claimed_at = now() - interval '2 hours' WHERE asset_id = ?", id);
        assertEquals(1, store.stuckJobs(15, 10).stream().filter(j -> j.assetId().equals(id)).count());
        assertTrue(store.claimJob(id, 1, "w2", 15), "a crashed worker's job is taken over");
        store.finishJob(id, 1, "DONE", null);
        assertFalse(store.claimJob(id, 1, "w3", 15), "DONE is never re-run");
        assertEquals(2, store.job(id, 1).orElseThrow().attempts() - 0, "two claims were counted");
    }

    @Test
    void aNewJobVersionSupersedesTheOldOne() {
        enrol(true);
        store.ensureJob(id, 1, "IMAGE");
        int v = store.newJobVersion(id, "IMAGE");
        assertEquals(2, v);
        assertEquals("SUPERSEDED", store.job(id, 1).orElseThrow().status());
        assertFalse(store.claimJob(id, 1, "w", 15), "a stale message cannot run");
        assertTrue(store.claimJob(id, 2, "w", 15));
    }

    @Test
    void outboxRowsAreTakenOnceAndRetriedWithBackoff() {
        store.enqueue(id, WorkflowScanMessage.EVENT_SCAN, new WorkflowScanMessage(id, 1, false), null);
        store.enqueue(id, WorkflowScanMessage.EVENT_SCAN, new WorkflowScanMessage(id, 2, false), OffsetDateTime.now().plusHours(1));
        List<WorkflowStore.OutboxRow> due = store.lockDue(500).stream().filter(r -> r.aggregateId().equals(id)).toList();
        assertEquals(1, due.size(), "the future row is not due");
        assertTrue(due.get(0).payload().contains("\"jobVersion\""));
        assertTrue(store.hasUnsentScan(id, 1));
        store.markOutboxFailed(due.get(0).id(), "broker down", OffsetDateTime.now().plusMinutes(5));
        assertEquals(0, store.lockDue(500).stream().filter(r -> r.aggregateId().equals(id)).count(), "backed off");
        jdbc.getJdbcTemplate().update("UPDATE moderation_outbox SET available_at = now() WHERE aggregate_id = ?", id);
        var again = store.lockDue(500).stream().filter(r -> r.aggregateId().equals(id)).toList();
        assertEquals(2, again.size());
        store.markSent(again.get(0).id());
        assertEquals(1, store.lockDue(500).stream().filter(r -> r.aggregateId().equals(id)).count(), "a sent row is never taken again");
    }

    @Test
    void theAuditTrailIsAppendOnly() {
        store.action(id, "SYSTEM", "workflow", null, "INTAKE", null, "PENDING_SCAN", "r", "m1", 1, Map.of("a", 1.0), Map.of("k", "v"));
        store.action(id, "REVIEWER", "mod", UUID.randomUUID(), "MANUAL_APPROVE", "REVIEW", "APPROVED", "looks fine", null, 1, null, null);
        var t = store.timeline(id);
        assertEquals(List.of("INTAKE", "MANUAL_APPROVE"), t.stream().map(WorkflowStore.Action::action).toList());
        assertEquals("looks fine", t.get(1).reason());
        assertThrows(Exception.class, () -> jdbc.getJdbcTemplate().update("UPDATE moderation_actions SET reason = 'edited' WHERE asset_id = ?", id), "UPDATE refused");
    }

    @Test
    void theAuditTrailCannotBeDeletedOutsideTheRetentionPurge() {
        store.action(id, "SYSTEM", "workflow", null, "INTAKE", null, "PENDING_SCAN", "r", null, null, null, null);
        // each failing statement would abort the PostgreSQL transaction, so use a savepoint-free check in a nested read: run it last
        Exception e = assertThrows(Exception.class, () -> jdbc.getJdbcTemplate().update("DELETE FROM moderation_actions WHERE asset_id = ?", id));
        assertTrue(String.valueOf(e.getMessage()).contains("retention purge"), e.getMessage());
    }

    @Test
    void falsePositivesAreMeasuredOnlyOverReviewedItems() {
        String surface = "wf-fp-" + UUID.randomUUID().toString().substring(0, 8);
        UUID overturned = UUID.randomUUID(), confirmed = UUID.randomUUID(), unreviewed = UUID.randomUUID(), appealed = UUID.randomUUID(), approved = UUID.randomUUID();
        for (UUID a : new UUID[]{overturned, confirmed, unreviewed, appealed, approved}) store.enrol(a, owner, surface, "IMAGE", true, null, "WF_TEST");
        // flagged, then a person APPROVED it  → a false positive
        store.action(overturned, "SYSTEM", "workflow", null, "AUTO_REVIEW", "SCANNING", "REVIEW", "r", "image-scorer:v1", 7, null, null);
        store.action(overturned, "REVIEWER", "mod", null, "MANUAL_APPROVE", "REVIEW", "APPROVED", "fine", null, 7, null, null);
        // flagged, a person confirmed
        store.action(confirmed, "SYSTEM", "workflow", null, "AUTO_REJECT", "SCANNING", "REJECTED", "r", "image-scorer:v1", 7, null, null);
        store.action(confirmed, "REVIEWER", "mod", null, "MANUAL_REJECT", "REJECTED", "REJECTED", "yes", null, 7, null, null);
        // flagged, nobody looked yet → in neither bucket
        store.action(unreviewed, "SYSTEM", "workflow", null, "AUTO_REVIEW", "SCANNING", "REVIEW", "r", "image-scorer:v1", 7, null, null);
        // rejected, the owner appealed, the appeal was overturned → also a false positive
        store.action(appealed, "SYSTEM", "workflow", null, "AUTO_REJECT", "SCANNING", "REJECTED", "r", "image-scorer:v1", 7, null, null);
        store.action(appealed, "ADMIN", "admin", null, "APPEAL_OVERTURNED", "REJECTED", "APPROVED", "appeal", null, 7, null, null);
        // approved by the system: not part of any rate
        store.action(approved, "SYSTEM", "workflow", null, "AUTO_APPROVE", "SCANNING", "APPROVED", "r", "image-scorer:v1", 7, null, null);

        Map<String, Object> stats = store.falsePositiveStats(30);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> rows = (List<Map<String, Object>>) stats.get("bySurfaceAndThreshold");
        var review = rows.stream().filter(m -> surface.equals(m.get("surface")) && "REVIEW".equals(m.get("autoStatus"))).findFirst().orElseThrow();
        assertEquals(2L, review.get("flagged"));
        assertEquals(1L, review.get("reviewed"));
        assertEquals(1L, review.get("overturned"));
        assertEquals(1.0, (Double) review.get("overturnRate"), 1e-9, "1 of 1 reviewed REVIEW items was overturned");
        var rej = rows.stream().filter(m -> surface.equals(m.get("surface")) && "REJECTED".equals(m.get("autoStatus"))).findFirst().orElseThrow();
        assertEquals(2L, rej.get("flagged"));
        assertEquals(2L, rej.get("reviewed"));
        assertEquals(1L, rej.get("overturned"), "the appeal that was overturned counts");
        assertEquals(1L, rej.get("confirmed"));
        assertEquals(0.5, (Double) rej.get("overturnRate"), 1e-9);
        assertEquals(0.5, (Double) rej.get("precisionAmongReviewed"), 1e-9);
        assertTrue(String.valueOf(stats.get("note")).contains("false NEGATIVES are not measured"));
        assertNotNull(stats.get("reviewQueue"));
        assertNotNull(stats.get("timeToDecisionSeconds"));
        assertNotNull(stats.get("humanTimeToDecisionSeconds"));
    }

    @Test
    void theSpecsResultsTableIsAViewOverTheModelScores() {
        new MediaModerationStore(jdbc, MAPPER).replaceResults(id, "image-scorer", List.of(new MediaModerationStore.ResultRow("image-scorer", "v1", null,
                ak.dev.nibras.app.moderation.safety.Category.SEXUAL, 0.42, null, "abc", "t", 12)));
        enrol(true);
        Map<String, Object> row = jdbc.queryForMap("SELECT model_name, model_version, score, workflow_status, appeal_status FROM moderation_results WHERE asset_id = :a", Map.of("a", id));
        assertEquals("image-scorer", row.get("model_name"));
        assertEquals("v1", row.get("model_version"));
        assertEquals("PENDING_SCAN", row.get("workflow_status"));
        assertEquals("NONE", row.get("appeal_status"));
    }

    @Test
    void appealsOpenOnceInsideTheWindowAndOnlyForTheOwnerOfARejection() {
        enrol(true);
        assertEquals(0, store.openAppeal(id, owner, "please look again", 14), "not rejected yet");
        store.cas(id, EnumSet.of(WorkflowStatus.PENDING_SCAN), WorkflowStatus.REJECTED, null, "POLICY_VIOLATION", "r", "system", true, 30);
        assertEquals(0, store.openAppeal(id, UUID.randomUUID(), "not mine", 14), "someone else's file");
        assertEquals(1, store.openAppeal(id, owner, "please look again", 14));
        assertEquals(0, store.openAppeal(id, owner, "twice", 14), "one appeal per decision");
        assertEquals("OPEN", store.find(id).orElseThrow().appealStatus());
        assertEquals(1, store.resolveAppeal(id, true, "mod"));
        assertEquals("OVERTURNED", store.find(id).orElseThrow().appealStatus());
        assertEquals(0, store.resolveAppeal(id, false, "mod"), "a resolved appeal stays resolved");
    }
}
