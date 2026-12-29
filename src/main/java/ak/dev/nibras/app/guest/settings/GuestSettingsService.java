package ak.dev.nibras.app.guest.settings;

import ak.dev.nibras.app.guest.events.GuestVisibilityChangedPublisher;
import ak.dev.nibras.app.guest.settings.GuestSettingsStore.Change;
import ak.dev.nibras.app.guest.settings.GuestSettingsStore.Switches;
import ak.dev.nibras.app.settings.discovery.entity.UserDiscoverability;
import ak.dev.nibras.app.settings.discovery.service.DiscoverabilityService;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.UUID;

/**
 * The owner's two guest switches live next to the discovery flags (GET/PUT /api/v1/settings/discovery):
 * <ul>
 *   <li>{@code guestVisible}: "show my profile and posts to people who aren't signed in" ({@code users.guest_visible});</li>
 *   <li>{@code searchIndexable}: "let search engines show my profile and posts" ({@code users.search_indexable}). It is the same
 *       choice as the older {@code indexable} flag of {@code user_discoverability}, so one write sets both and the two can never
 *       disagree. On read it is reported as false while {@code guestVisible} is false (derived, never stored).</li>
 * </ul>
 * A change publishes {@link GuestVisibilityChangedPublisher#guestVisibilityChanged} after the commit (Phase 3 purges the cache).
 */
@Service
public class GuestSettingsService {

    /** Both switches as the API shows them. {@code searchIndexable} is the effective one. */
    public record View(boolean guestVisible, boolean searchIndexable) {
    }

    private final DiscoverabilityService discoverability;
    private final GuestSettingsStore store;
    private final GuestVisibilityChangedPublisher publisher;

    public GuestSettingsService(DiscoverabilityService discoverability, GuestSettingsStore store, GuestVisibilityChangedPublisher publisher) {
        this.discoverability = discoverability;
        this.store = store;
        this.publisher = publisher;
    }

    /** The flags of the discovery screen plus the guest switches. */
    public record Snapshot(UserDiscoverability flags, View guest) {
    }

    @Transactional(readOnly = true)
    public Snapshot get(UUID userId) {
        return new Snapshot(discoverability.get(userId), view(store.read(userId).orElse(new Switches(true, true))));
    }

    /**
     * Partial update: a null field is left unchanged. {@code indexable} (old name) and {@code searchIndexable} (new name) are
     * the same switch; when both are sent, {@code searchIndexable} wins.
     */
    @Transactional
    public Snapshot update(UUID userId, Boolean byUsername, Boolean byPhone, Boolean byEmail, Boolean byQr,
                           Boolean indexable, Boolean searchIndexable, Boolean guestVisible) {
        Boolean search = searchIndexable != null ? searchIndexable : indexable;
        UserDiscoverability flags = discoverability.update(userId, byUsername, byPhone, byEmail, byQr, search);
        Change change = store.update(userId, guestVisible, search).orElse(null);
        if (change != null && change.changed()) publishAfterCommit(userId);
        Switches now = change != null ? change.after() : new Switches(true, true);
        return new Snapshot(flags, view(now));
    }

    @Transactional
    public void ackNotice(UUID userId) {
        store.ackNotice(userId);
    }

    @Transactional(readOnly = true)
    public boolean noticeNeeded(UUID userId) {
        return store.noticeNeeded(userId);
    }

    static View view(Switches s) {
        return new View(s.guestVisible(), s.effectiveSearchIndexable());
    }

    private void publishAfterCommit(UUID userId) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    publisher.guestVisibilityChanged(userId);
                }
            });
        } else {
            publisher.guestVisibilityChanged(userId);
        }
    }
}
