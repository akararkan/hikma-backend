package ak.dev.nibras.app.chat.extras;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/** BF1 SQL of {@link ChatMaintenanceJobs} against the real local Postgres, rolled back. */
class ChatMaintenanceJobsIT extends ChatDbSupport {

    ChatMaintenanceJobs jobs;
    static final String KIND = "TEST_KIND_BF1";

    @BeforeEach
    void wire() { jobs = new ChatMaintenanceJobs(jdbc); }

    @Test
    void onlyOneLiveJobPerKind() {
        ChatMaintenanceJobs.Job j = jobs.start(KIND, UUID.randomUUID(), 50).orElseThrow();
        assertEquals("RUNNING", j.status());
        assertTrue(jobs.start(KIND, UUID.randomUUID(), 50).isEmpty(), "a second live job of the same kind is refused");
        assertTrue(jobs.setStatus(j.id(), "RUNNING", "PAUSED"));
        assertTrue(jobs.start(KIND, UUID.randomUUID(), 50).isEmpty(), "PAUSED still counts as live");
        assertTrue(jobs.finish(j.id(), "CANCELLED"));
        assertTrue(jobs.start(KIND, UUID.randomUUID(), 50).isPresent(), "after cancel a new one may start");
    }

    @Test
    void theLeaseGivesOneBatchToOneInstanceAndCarriesTheThrottlePause() {
        ChatMaintenanceJobs.Job j = jobs.start(KIND, null, 10).orElseThrow();
        assertTrue(jobs.leaseRunning(KIND, 120).isPresent());
        assertTrue(jobs.leaseRunning(KIND, 120).isEmpty(), "leased: nobody else may run the next batch");
        jobs.progress(j.id(), "cursor-1", 200, 0, 0);
        ChatMaintenanceJobs.Job after = jobs.leaseRunning(KIND, 120).orElseThrow();
        assertEquals("cursor-1", after.cursor());
        assertEquals(200, after.processed());
        jobs.progress(j.id(), "cursor-2", 200, 1, 20_000);          // throttle: next page in 20 s
        assertTrue(jobs.leaseRunning(KIND, 120).isEmpty(), "the throttle pause holds the next page back");
        ChatMaintenanceJobs.Job done = jobs.find(j.id()).orElseThrow();
        assertEquals(400, done.processed());
        assertEquals(1, done.failed());
        assertEquals("cursor-2", done.cursor());
    }

    @Test
    void pausedJobsAreNotLeasedAndRateCanChange() {
        ChatMaintenanceJobs.Job j = jobs.start(KIND, null, 10).orElseThrow();
        jobs.setStatus(j.id(), "RUNNING", "PAUSED");
        assertTrue(jobs.leaseRunning(KIND, 120).isEmpty());
        assertTrue(jobs.setRate(j.id(), 500));
        assertTrue(jobs.setStatus(j.id(), "PAUSED", "RUNNING"));
        assertEquals(500, jobs.leaseRunning(KIND, 120).orElseThrow().perSecond());
    }

    @Test
    void aFailedBatchKeepsTheCursorAndRecordsTheError() {
        ChatMaintenanceJobs.Job j = jobs.start(KIND, null, 10).orElseThrow();
        jobs.progress(j.id(), "c1", 5, 0, 0);
        jobs.batchFailed(j.id(), "index: es down");
        ChatMaintenanceJobs.Job x = jobs.find(j.id()).orElseThrow();
        assertEquals("c1", x.cursor());
        assertEquals("index: es down", x.error());
        assertTrue(jobs.leaseRunning(KIND, 120).isEmpty(), "retried after a short back-off, not immediately");
        assertTrue(jobs.finish(j.id(), "DONE"));
        assertFalse(jobs.finish(j.id(), "DONE"), "finishing twice is a no-op");
    }
}
