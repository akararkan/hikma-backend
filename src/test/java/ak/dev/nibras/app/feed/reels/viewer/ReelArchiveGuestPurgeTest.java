package ak.dev.nibras.app.feed.reels.viewer;

import ak.dev.nibras.app.guest.events.GuestVisibilityChangedPublisher;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.UUID;

import static org.mockito.Mockito.*;

/** Archiving a reel (and bringing it back) must reach the guest projection. */
class ReelArchiveGuestPurgeTest {

    @Test
    void archiveAndUnarchiveBothPurge() {
        ReelMetaStore store = new ReelMetaStore(mock(NamedParameterJdbcTemplate.class));
        GuestVisibilityChangedPublisher purge = mock(GuestVisibilityChangedPublisher.class);
        ReflectionTestUtils.setField(store, "guestPurge", purge);
        UUID reel = UUID.randomUUID();
        store.setArchived(reel, UUID.randomUUID(), true);
        store.setArchived(reel, UUID.randomUUID(), false);
        verify(purge, times(2)).postVisibilityChanged(reel);
    }
}
