package ak.dev.nibras.app.guest.settings;

import ak.dev.nibras.app.guest.events.GuestVisibilityChangedPublisher;
import ak.dev.nibras.app.guest.settings.GuestSettingsStore.Change;
import ak.dev.nibras.app.guest.settings.GuestSettingsStore.Switches;
import ak.dev.nibras.app.settings.discovery.entity.UserDiscoverability;
import ak.dev.nibras.app.settings.discovery.service.DiscoverabilityService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class GuestSettingsServiceTest {

    private final UUID me = UUID.randomUUID();
    private DiscoverabilityService discoverability;
    private GuestSettingsStore store;
    private GuestVisibilityChangedPublisher publisher;
    private GuestSettingsService service;

    @BeforeEach
    void setUp() {
        discoverability = mock(DiscoverabilityService.class);
        store = mock(GuestSettingsStore.class);
        publisher = mock(GuestVisibilityChangedPublisher.class);
        service = new GuestSettingsService(discoverability, store, publisher);
        when(discoverability.get(me)).thenReturn(UserDiscoverability.defaultsFor(me));
        when(discoverability.update(eq(me), any(), any(), any(), any(), any())).thenReturn(UserDiscoverability.defaultsFor(me));
    }

    @Test
    void searchIndexableIsFalseWhileGuestVisibleIsFalse() {
        when(store.read(me)).thenReturn(Optional.of(new Switches(false, true)));
        var snap = service.get(me);
        assertThat(snap.guest().guestVisible()).isFalse();
        assertThat(snap.guest().searchIndexable()).isFalse();
    }

    @Test
    void bothOnByDefaultAndForAnAccountWithNoRow() {
        when(store.read(me)).thenReturn(Optional.empty());
        assertThat(service.get(me).guest()).isEqualTo(new GuestSettingsService.View(true, true));
    }

    @Test
    void anAbsentFieldIsLeftAlone() {
        when(store.update(me, null, null)).thenReturn(Optional.of(new Change(new Switches(true, true), new Switches(true, true))));
        service.update(me, null, null, null, null, null, null, null);
        verify(store).update(me, null, null);
        verify(discoverability).update(me, null, null, null, null, null);
        verify(publisher, never()).guestVisibilityChanged(any());
    }

    @Test
    void theOldIndexableFlagAndSearchIndexableAreOneSwitch() {
        when(store.update(any(), any(), any())).thenReturn(Optional.of(new Change(new Switches(true, true), new Switches(true, false))));
        service.update(me, null, null, null, null, false, null, null);
        verify(store).update(me, null, false);                                        // the legacy field also writes users.search_indexable
        verify(discoverability).update(me, null, null, null, null, false);
        service.update(me, null, null, null, null, true, false, null);                // both sent: the new name wins
        verify(discoverability, org.mockito.Mockito.times(2)).update(me, null, null, null, null, false);   // once per call
        verify(store, org.mockito.Mockito.times(2)).update(me, null, false);
    }

    @Test
    void aChangePublishesAndANoChangeDoesNot() {
        when(store.update(me, false, null)).thenReturn(Optional.of(new Change(new Switches(true, true), new Switches(false, true))));
        var snap = service.update(me, null, null, null, null, null, null, false);
        assertThat(snap.guest().guestVisible()).isFalse();
        assertThat(snap.guest().searchIndexable()).isFalse();
        verify(publisher).guestVisibilityChanged(me);                                  // no transaction here, so it is called at once
        when(store.update(me, false, null)).thenReturn(Optional.of(new Change(new Switches(false, true), new Switches(false, true))));
        service.update(me, null, null, null, null, null, null, false);
        verify(publisher).guestVisibilityChanged(me);                                  // still exactly once
    }

    @Test
    void theNoticeIsAcknowledgedThroughTheStore() {
        service.ackNotice(me);
        verify(store).ackNotice(me);
        when(store.noticeNeeded(me)).thenReturn(true);
        assertThat(service.noticeNeeded(me)).isTrue();
    }
}
