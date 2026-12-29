package ak.dev.nibras.app.media.image;

import ak.dev.nibras.app.media.image.ImageModel.Lane;
import ak.dev.nibras.app.media.image.ImageModel.Status;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static ak.dev.nibras.app.media.image.ImageTestSupport.row;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.*;

/** The sweeper: the database is the truth, the queue is the fast path (a lost message / crashed worker must not strand an image). */
class ImageSweeperTest {

    ImageStore store;
    ImageJobPublisher publisher;
    ImageOptimizationProperties props;
    ImageSweeper sweeper;
    final UUID id = UUID.randomUUID();

    @BeforeEach
    void setUp() {
        store = mock(ImageStore.class);
        publisher = mock(ImageJobPublisher.class);
        props = new ImageOptimizationProperties();
        props.setMode("ACTIVE");
        props.getRetry().setMaxAttempts(3);
        sweeper = new ImageSweeper(store, publisher, props);
        when(store.cas(any(), anyCollection(), any(), any(), any(), anyInt())).thenReturn(true);
    }

    @Test @DisplayName("mode OFF: the sweeper does nothing at all")
    void offIsInert() {
        props.setMode("OFF");
        sweeper.sweep();
        verifyNoInteractions(store, publisher);
    }

    @Test @DisplayName("a stuck image is re-enqueued on BOTH lanes, counting one more attempt")
    void requeuesBothLanes() {
        var r = row(id, Status.PROCESSING, 1, "cfg", 0);
        when(store.stuck(anyInt(), anyInt())).thenReturn(List.of(r));
        when(store.jobState(any(), any(), anyInt(), any())).thenReturn(Optional.of("CLAIMED"));
        sweeper.sweep();
        verify(store).cas(id, java.util.EnumSet.of(Status.PROCESSING), Status.PROCESSING, null, null, 1);
        for (Lane l : Lane.values()) {
            verify(store).ensureJob(id, l, 1, "cfg");
            verify(store).requeueJob(id, l, 1, "cfg", "swept");
            verify(publisher).publish(r, l, 1);
        }
    }

    @Test @DisplayName("a lane whose job is already DONE is not re-run")
    void skipsDoneLane() {
        var r = row(id, Status.PARTIAL, 1, "cfg", 0);
        when(store.stuck(anyInt(), anyInt())).thenReturn(List.of(r));
        when(store.jobState(id, Lane.FAST, 1, "cfg")).thenReturn(Optional.of("DONE"));
        when(store.jobState(id, Lane.ENHANCE, 1, "cfg")).thenReturn(Optional.of("QUEUED"));
        sweeper.sweep();
        verify(publisher, never()).publish(r, Lane.FAST, 1);
        verify(publisher).publish(r, Lane.ENHANCE, 1);
    }

    @Test @DisplayName("retries exhausted + nothing displayable → FAILED (RETRIES_EXHAUSTED), nothing published")
    void exhaustedFails() {
        var r = row(id, Status.PROCESSING, 1, "cfg", 2);          // attempts+1 >= max(3)
        when(store.stuck(anyInt(), anyInt())).thenReturn(List.of(r));
        sweeper.sweep();
        verify(store).cas(eq(id), anyCollection(), eq(Status.FAILED), eq("RETRIES_EXHAUSTED"), anyString(), eq(1));
        verifyNoInteractions(publisher);
    }

    @Test @DisplayName("retries exhausted but already displayable (PARTIAL) → the status is KEPT, never downgraded to FAILED")
    void exhaustedKeepsDisplayable() {
        var r = row(id, Status.PARTIAL, 1, "cfg", 2);
        when(store.stuck(anyInt(), anyInt())).thenReturn(List.of(r));
        sweeper.sweep();
        verify(store).cas(eq(id), anyCollection(), eq(Status.PARTIAL), eq("RETRIES_EXHAUSTED"), anyString(), eq(1));
    }

    @Test @DisplayName("if someone else moved the row first (CAS lost), nothing is published")
    void casLost() {
        var r = row(id, Status.PROCESSING, 1, "cfg", 0);
        when(store.stuck(anyInt(), anyInt())).thenReturn(List.of(r));
        when(store.cas(any(), anyCollection(), any(), any(), any(), anyInt())).thenReturn(false);
        sweeper.sweep();
        verifyNoInteractions(publisher);
    }

    @Test @DisplayName("an exception in one sweep is contained — the scheduler thread must survive")
    void exceptionsContained() {
        when(store.stuck(anyInt(), anyInt())).thenThrow(new RuntimeException("db down"));
        sweeper.sweep();
    }
}
