package ak.dev.nibras.app.moderation.safety;

import ak.dev.nibras.app.moderation.safety.MediaModerationStore.BlockInfo;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/** The proxy gate (spec §11.2 "Security and exposure"): nothing unapproved is reachable; nothing changes unless enforcing. */
class MediaHoldServiceTest {

    ShieldGemmaProperties props;
    MediaModerationStore store;
    MediaHoldService holds;
    final UUID id = UUID.randomUUID();
    String key() { return "media/" + id + "/jpeg_1080.jpg"; }

    @BeforeEach
    void setUp() {
        props = new ShieldGemmaProperties();
        props.setEnabled(true);
        props.setApiKey("k");
        props.setMode(SafetyMode.ESCALATION);
        store = mock(MediaModerationStore.class);
        holds = new MediaHoldService(props, store, 60_000);
    }

    @Test
    void blocksTableForEveryStateAndFlagCombination() {
        // enforcing rows
        assertTrue(MediaHoldService.blocks(new BlockInfo("HELD", true, false)));
        assertTrue(MediaHoldService.blocks(new BlockInfo("REJECTED", true, false)));
        assertTrue(MediaHoldService.blocks(new BlockInfo("PENDING", true, true)), "required surface stays hidden until scanned");
        assertFalse(MediaHoldService.blocks(new BlockInfo("PENDING", true, false)), "non-required surfaces stay visible while scanned");
        assertFalse(MediaHoldService.blocks(new BlockInfo("APPROVED", true, true)));
        // SHADOW rows are never enforcing: nothing is ever hidden by them
        for (String st : new String[]{"HELD", "REJECTED", "PENDING", "APPROVED"}) {
            assertFalse(MediaHoldService.blocks(new BlockInfo(st, false, true)), st);
        }
    }

    @Test
    void servesFromTheDatabaseOnlyForAssetScopedKeys() {
        when(store.blockInfo(id)).thenReturn(Optional.of(new BlockInfo("HELD", true, false)));
        assertTrue(holds.isBlocked(key()));
        assertTrue(holds.isBlocked("images/" + id + "/v1/medium.avif"));
        assertFalse(holds.isBlocked("posts/media/abc.jpg"));
        assertFalse(holds.isBlocked("research/" + id + "/cover.jpg"));
        assertFalse(holds.isBlocked(null));
        assertFalse(holds.isBlocked("media/not-a-uuid/x.jpg"));
    }

    @Test
    void unknownAssetsAreNotBlocked() {
        when(store.blockInfo(id)).thenReturn(Optional.empty());
        assertFalse(holds.isBlocked(key()));
    }

    @Test
    void offAndShadowAndDisabledNeverTouchTheDatabase() {
        for (SafetyMode m : new SafetyMode[]{SafetyMode.OFF, SafetyMode.SHADOW}) {
            props.setMode(m);
            assertFalse(holds.isBlocked(key()));
        }
        props.setMode(SafetyMode.FULL);
        props.setEnabled(false);
        assertFalse(holds.isBlocked(key()));
        verifyNoInteractions(store);
    }

    @Test
    void rollbackToShadowReleasesEveryHoldImmediately() {
        when(store.blockInfo(id)).thenReturn(Optional.of(new BlockInfo("HELD", true, false)));
        assertTrue(holds.isBlocked(key()));
        props.setMode(SafetyMode.SHADOW);
        assertFalse(holds.isBlocked(key()));
    }

    @Test
    void resultsAreCachedAndInvalidatedOnChange() {
        when(store.blockInfo(id)).thenReturn(Optional.of(new BlockInfo("PENDING", true, true)));
        assertTrue(holds.isBlocked(key()));
        assertTrue(holds.isBlocked(key()));
        verify(store, times(1)).blockInfo(id);
        when(store.blockInfo(id)).thenReturn(Optional.of(new BlockInfo("APPROVED", true, true)));
        assertTrue(holds.isBlocked(key()), "still the cached answer until invalidated");
        holds.invalidate(id);
        assertFalse(holds.isBlocked(key()));
    }

    @Test
    void aDatabaseErrorKeepsThePreviousAnswerOrFailsOpenForDeliveryOnly() {
        when(store.blockInfo(id)).thenThrow(new RuntimeException("db down"));
        assertFalse(holds.isBlocked(key()), "no previous answer: media delivery must not break");
        MediaHoldService zeroTtl = new MediaHoldService(props, store, 0);
        reset(store);
        when(store.blockInfo(id)).thenReturn(Optional.of(new BlockInfo("HELD", true, false)));
        assertTrue(zeroTtl.isBlocked(key()));
        when(store.blockInfo(any())).thenThrow(new RuntimeException("db down"));
        assertTrue(zeroTtl.isBlocked(key()), "a previously blocked asset stays blocked through an outage");
    }

    @Test
    void assetIdIsParsedFromBothKeyLayouts() {
        assertEquals(Optional.of(id), MediaHoldService.assetOf("media/" + id + "/hls/master.m3u8"));
        assertEquals(Optional.of(id), MediaHoldService.assetOf("images/" + id + "/v2/thumb@2x.webp"));
        assertTrue(MediaHoldService.assetOf("originals/2026/01/" + id + "/x.jpg").isEmpty());
    }
}
