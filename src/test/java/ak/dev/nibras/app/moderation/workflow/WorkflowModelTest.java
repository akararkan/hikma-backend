package ak.dev.nibras.app.moderation.workflow;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;

import static org.junit.jupiter.api.Assertions.*;

/** The pure parts: status machine, gate mapping, configuration guards, back-off, grandfather rule. */
class WorkflowModelTest {

    @Test
    void everyStatusMapsToTheProxyGateAndOnlyApprovedIsPublic() {
        assertEquals("PENDING", WorkflowStatus.PENDING_SCAN.gate());
        assertEquals("PENDING", WorkflowStatus.SCANNING.gate());
        assertEquals("PENDING", WorkflowStatus.SCAN_FAILED.gate(), "SCAN_FAILED stays private");
        assertEquals("HELD", WorkflowStatus.REVIEW.gate(), "REVIEW stays private until a moderator approves");
        assertEquals("REJECTED", WorkflowStatus.REJECTED.gate());
        assertEquals("APPROVED", WorkflowStatus.APPROVED.gate());
        for (WorkflowStatus s : WorkflowStatus.values()) assertEquals(s == WorkflowStatus.APPROVED, s.isPublic(), s.name());
    }

    @Test
    void transitionsFollowTheSpecAndNothingMovesToItself() {
        for (WorkflowStatus s : WorkflowStatus.values()) assertFalse(s.canMoveTo(s), s + " → itself");
        assertTrue(WorkflowStatus.PENDING_SCAN.canMoveTo(WorkflowStatus.SCANNING));
        assertTrue(WorkflowStatus.SCANNING.canMoveTo(WorkflowStatus.APPROVED));
        assertTrue(WorkflowStatus.SCANNING.canMoveTo(WorkflowStatus.REVIEW));
        assertTrue(WorkflowStatus.SCANNING.canMoveTo(WorkflowStatus.REJECTED));
        assertTrue(WorkflowStatus.SCANNING.canMoveTo(WorkflowStatus.SCAN_FAILED));
        assertTrue(WorkflowStatus.SCAN_FAILED.canMoveTo(WorkflowStatus.PENDING_SCAN), "retry");
        assertTrue(WorkflowStatus.REVIEW.canMoveTo(WorkflowStatus.APPROVED));
        assertTrue(WorkflowStatus.REVIEW.canMoveTo(WorkflowStatus.REJECTED));
        assertTrue(WorkflowStatus.REJECTED.canMoveTo(WorkflowStatus.APPROVED), "appeal overturned");
        assertFalse(WorkflowStatus.REVIEW.canMoveTo(WorkflowStatus.SCAN_FAILED));
        assertFalse(WorkflowStatus.REJECTED.canMoveTo(WorkflowStatus.SCANNING), "a rejected file is not silently re-scanned");
    }

    @Test
    void parseAndLegacyDerivation() {
        assertEquals(WorkflowStatus.REVIEW, WorkflowStatus.parse(" review "));
        assertNull(WorkflowStatus.parse("nope"));
        assertNull(WorkflowStatus.parse(null));
        assertEquals(WorkflowStatus.APPROVED, WorkflowStatus.fromGate("APPROVED"));
        assertEquals(WorkflowStatus.REVIEW, WorkflowStatus.fromGate("HELD"));
        assertEquals(WorkflowStatus.PENDING_SCAN, WorkflowStatus.fromGate("PENDING"));
    }

    @Test
    void modes() {
        assertFalse(WorkflowMode.OFF.active());
        assertTrue(WorkflowMode.SHADOW.active());
        assertFalse(WorkflowMode.SHADOW.enforcing(), "SHADOW never changes visibility");
        assertTrue(WorkflowMode.ENFORCE.enforcing());
        assertEquals(WorkflowMode.OFF, new WorkflowProperties().getMode(), "the default is the rollback");
    }

    @Test
    void enforceNeedsACutoffAndCannotProtectABucketCdn() {
        WorkflowProperties p = new WorkflowProperties();
        p.setMode(WorkflowMode.ENFORCE);
        assertThrows(IllegalStateException.class, () -> p.validate(false), "no grandfather cutoff");
        p.setGrandfatherBefore(Instant.parse("2026-12-20T00:00:00Z"));
        assertDoesNotThrow(() -> p.validate(false));
        assertThrows(IllegalStateException.class, () -> p.validate(true), "BUCKET CDN would serve quarantined files");
        p.setAllowBucketCdn(true);
        assertDoesNotThrow(() -> p.validate(true));
    }

    @Test
    void offAndShadowNeverRequireACutoff() {
        WorkflowProperties p = new WorkflowProperties();
        assertDoesNotThrow(() -> p.validate(true));
        p.setMode(WorkflowMode.SHADOW);
        assertDoesNotThrow(() -> p.validate(true));
    }

    @Test
    void aScanFailureCanNeverBeConfiguredToApprove() {
        WorkflowProperties p = new WorkflowProperties();
        p.getMalware().setEnabled(true);
        p.getMalware().setFailClosed(false);
        assertThrows(IllegalStateException.class, () -> p.validate(false));
        p.getRetry().setMaxAttempts(0);
        p.getMalware().setFailClosed(true);
        assertThrows(IllegalStateException.class, () -> p.validate(false));
    }

    @Test
    void backoffGrowsStaysWithinJitterAndRepeatsTheLastValue() {
        WorkflowProperties p = new WorkflowProperties();
        long a1 = p.backoffMillis(1, 0.5), a2 = p.backoffMillis(2, 0.5), a3 = p.backoffMillis(3, 0.5);
        assertEquals(5_000, a1);
        assertTrue(a1 < a2 && a2 < a3);
        assertEquals(3_600_000, p.backoffMillis(6, 0.5));
        assertEquals(3_600_000, p.backoffMillis(60, 0.5), "past the table the last delay repeats");
        for (double r : new double[]{0, 0.25, 0.5, 0.75, 1}) {
            long v = p.backoffMillis(3, r);
            assertTrue(v >= 120_000 * 0.8 - 1 && v <= 120_000 * 1.2 + 1, "jitter ±20 %: " + v);
        }
        assertTrue(p.backoffMillis(1, 0) >= 1000, "never sub-second");
    }

    @Test
    void grandfatherRule() {
        Instant cutoff = Instant.parse("2026-12-20T00:00:00Z");
        LocalDateTime before = LocalDateTime.ofInstant(cutoff.minusSeconds(3600), ZoneId.systemDefault());
        LocalDateTime after = LocalDateTime.ofInstant(cutoff.plusSeconds(3600), ZoneId.systemDefault());
        assertFalse(WorkflowStore.isNewerThan(before, cutoff), "legacy stays public");
        assertTrue(WorkflowStore.isNewerThan(after, cutoff), "new and unenrolled = private");
        assertTrue(WorkflowStore.isNewerThan(LocalDateTime.ofInstant(cutoff, ZoneId.systemDefault()), cutoff), "at the cutoff counts as new");
        assertFalse(WorkflowStore.isNewerThan(null, cutoff), "an unknown asset is not ours to hide");
        assertTrue(WorkflowStore.isNewerThan(before, null), "no cutoff: fail closed");
    }

    @Test
    void surfaceFilter() {
        WorkflowProperties p = new WorkflowProperties();
        assertTrue(p.covers("avatar"), "empty list = everything");
        p.setSurfaces(java.util.List.of("avatar"));
        assertTrue(p.covers("avatar"));
        assertFalse(p.covers("post-media"));
    }
}
