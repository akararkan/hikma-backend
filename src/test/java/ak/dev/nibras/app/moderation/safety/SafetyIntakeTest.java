package ak.dev.nibras.app.moderation.safety;

import ak.dev.nibras.app.common.exception.AppException;
import ak.dev.nibras.app.media.enums.MediaKind;
import ak.dev.nibras.app.media.enums.MediaSurface;
import ak.dev.nibras.app.media.repository.MediaAssetRepository;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** The upload hook: inert when disabled / OFF, enrols only what the plan scans, fails closed on required surfaces. */
class SafetyIntakeTest {

    ShieldGemmaProperties props;
    MediaModerationStore store;
    SafetyScanPublisher publisher;
    SafetyIntake intake;
    final UUID id = UUID.randomUUID(), owner = UUID.randomUUID();

    @BeforeEach
    void setUp() {
        props = new ShieldGemmaProperties();
        props.setEnabled(true);
        props.setApiKey("k");
        props.setMode(SafetyMode.FULL);
        store = mock(MediaModerationStore.class);
        publisher = mock(SafetyScanPublisher.class);
        intake = new SafetyIntake(props, new FusionProperties(), store, publisher, mock(MediaAssetRepository.class), new SimpleMeterRegistry());
    }

    @Test
    void disabledOrOffDoesAbsolutelyNothing() {
        props.setEnabled(false);
        props.setMode(SafetyMode.SHADOW);
        intake.enroll(id, owner, MediaSurface.AVATAR, MediaKind.IMAGE, 0.1);
        props.setEnabled(true);
        props.setMode(SafetyMode.OFF);
        intake.enroll(id, owner, MediaSurface.AVATAR, MediaKind.IMAGE, 0.1);
        verifyNoInteractions(store, publisher);
    }

    @Test
    void fullModeEnrolsAnAvatarAsHoldUntilScannedAndPublishesAtHighPriority() {
        when(store.insertIfAbsent(any(), any(), any(), any(), any(), anyBoolean(), anyBoolean(), anyBoolean(), any(), any())).thenReturn(true);
        intake.enroll(id, owner, MediaSurface.AVATAR, MediaKind.IMAGE, 0.1);
        verify(store).insertIfAbsent(eq(id), eq(owner), eq("avatar"), eq("IMAGE"), eq(SafetyMode.FULL), eq(true), eq(true), eq(false), eq(0.1), any());
        verify(publisher).publishScan(id, false, true);
    }

    @Test
    void shadowEnrolsWithoutEnforcementOrHold() {
        props.setMode(SafetyMode.SHADOW);
        when(store.insertIfAbsent(any(), any(), any(), any(), any(), anyBoolean(), anyBoolean(), anyBoolean(), any(), any())).thenReturn(true);
        intake.enroll(id, owner, MediaSurface.AVATAR, MediaKind.IMAGE, 0.1);
        verify(store).insertIfAbsent(eq(id), eq(owner), eq("avatar"), eq("IMAGE"), eq(SafetyMode.SHADOW), eq(false), eq(false), eq(false), eq(0.1), any());
    }

    @Test
    void anItemThePlanDoesNotScanCreatesNoRow() {
        props.setMode(SafetyMode.ESCALATION);
        props.setMonitoringSampleRate(0.0);
        intake.enroll(id, owner, MediaSurface.POST_MEDIA, MediaKind.IMAGE, 0.01);   // first model clean, not sampled
        verifyNoInteractions(store, publisher);
    }

    @Test
    void privateAndNonVisualSurfacesAndKindsAreNeverEnrolled() {
        intake.enroll(id, owner, MediaSurface.CHAT_MEDIA, MediaKind.IMAGE, 0.99);
        intake.enroll(id, owner, MediaSurface.POST_MEDIA, MediaKind.AUDIO, null);
        intake.enroll(id, owner, MediaSurface.POST_MEDIA, MediaKind.FILE, null);
        verifyNoInteractions(store, publisher);
    }

    @Test
    void aRequiredSurfaceThatCannotBeEnrolledIsRefusedFailClosed() {
        when(store.insertIfAbsent(any(), any(), any(), any(), any(), anyBoolean(), anyBoolean(), anyBoolean(), any(), any()))
                .thenThrow(new RuntimeException("db down"));
        AppException e = assertThrows(AppException.class, () -> intake.enroll(id, owner, MediaSurface.AVATAR, MediaKind.IMAGE, 0.1));
        assertEquals(503, e.getStatus().value());
    }

    @Test
    void aNonRequiredSurfaceThatCannotBeEnrolledDoesNotFailTheUpload() {
        when(store.insertIfAbsent(any(), any(), any(), any(), any(), anyBoolean(), anyBoolean(), anyBoolean(), any(), any()))
                .thenThrow(new RuntimeException("db down"));
        assertDoesNotThrow(() -> intake.enroll(id, owner, MediaSurface.POST_MEDIA, MediaKind.IMAGE, 0.1));
        verify(publisher, never()).publishScan(any(), anyBoolean(), anyBoolean());
    }

    @Test
    void aDuplicateEnrolmentIsNotRepublished() {
        when(store.insertIfAbsent(any(), any(), any(), any(), any(), anyBoolean(), anyBoolean(), anyBoolean(), any(), any())).thenReturn(false);
        intake.enroll(id, owner, MediaSurface.POST_MEDIA, MediaKind.IMAGE, 0.1);
        verify(publisher, never()).publishScan(any(), anyBoolean(), anyBoolean());
    }

    @Test
    void recheckOfAReportedAssetMarksItAndQueuesARescan() {
        when(store.find(id)).thenReturn(java.util.Optional.of(mock(MediaModerationStore.Row.class)));
        assertTrue(intake.recheck(id, true));
        verify(store).markReported(id);
        verify(publisher).publishScan(id, true, true);
        props.setMode(SafetyMode.OFF);
        assertFalse(intake.recheck(id, true));
    }
}
