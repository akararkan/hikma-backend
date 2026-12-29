package ak.dev.nibras.app.feed.reels.viewer;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Handle changes (spec §3.2): rate limit, reservation of the old handle, verified look-alikes, display-name policy. */
class HandleGuardTest {

    final UUID me = UUID.randomUUID();
    ReelMetaStore store = mock(ReelMetaStore.class);
    ReelViewerProperties props = new ReelViewerProperties();
    HandleGuard guard = new HandleGuard(store, props);

    @Test
    void aSecondChangeWithinTheWindowIsRefused() {
        when(store.lastHandleChange(me)).thenReturn(Optional.of(Instant.now().minus(Duration.ofDays(3))));
        assertThatThrownBy(() -> guard.checkChange(me, "old", "new1")).hasFieldOrPropertyWithValue("errorCode", "HANDLE_CHANGE_TOO_SOON");
        when(store.lastHandleChange(me)).thenReturn(Optional.of(Instant.now().minus(Duration.ofDays(15))));
        when(store.verifiedHandles()).thenReturn(List.of());
        guard.checkChange(me, "old", "new1");
    }

    @Test
    void aReservedHandleAndAVerifiedLookAlikeAreRefused() {
        when(store.lastHandleChange(me)).thenReturn(Optional.empty());
        when(store.reservedForOther(eq("taken"), eq(me), any())).thenReturn(true);
        assertThatThrownBy(() -> guard.checkChange(me, "old", "taken")).hasFieldOrPropertyWithValue("errorCode", "HANDLE_RESERVED");
        when(store.verifiedHandles()).thenReturn(List.of(Map.entry(UUID.randomUUID(), "sheikh.omar")));
        assertThatThrownBy(() -> guard.checkChange(me, "old", "sheikh_0mar")).hasFieldOrPropertyWithValue("errorCode", "HANDLE_LOOKALIKE");
        guard.checkChange(me, "old", "sheikh.omar.fan.club");
    }

    @Test
    void theOwnersOwnVerifiedHandleIsNotALookAlikeOfItself() {
        when(store.lastHandleChange(me)).thenReturn(Optional.empty());
        when(store.verifiedHandles()).thenReturn(List.of(Map.entry(me, "sara.k")));
        guard.checkChange(me, "sara.k2", "sara_k");
    }

    @Test
    void aChangeReservesTheOldHandle() {
        guard.recordChange(me, "old", "new");
        verify(store).recordHandleChange(eq(me), eq("old"), eq("new"), any(), argThat(r -> r.isAfter(Instant.now().plus(Duration.ofDays(29)))));
        guard.recordChange(me, "same", "SAME");
        verifyNoMoreInteractions(store);
    }

    @Test
    void displayNamesFollowTheFakeBadgePolicy() {
        assertThat(guard.sanitizeDisplayName("Sara ✔")).isEqualTo("Sara");
        props.getNames().setFakeBadgePolicy("REJECT");
        assertThatThrownBy(() -> guard.sanitizeDisplayName("Sara ✔")).hasFieldOrPropertyWithValue("errorCode", "DISPLAY_NAME_FAKE_BADGE");
        assertThatThrownBy(() -> guard.sanitizeDisplayName("​‮")).hasFieldOrPropertyWithValue("errorCode", "DISPLAY_NAME_INVISIBLE");
    }
}
