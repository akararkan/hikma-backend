package ak.dev.nibras.app.guest.events;

import ak.dev.nibras.app.settings.data.erasure.AccountErasure;
import ak.dev.nibras.app.user.privacy.AccountPrivacyService;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/**
 * Owner-level changes the app already announces as Spring events, turned into guest purges without touching the services that publish them:
 * a deletion request or erasure (account hidden at once) and the private-account switch.
 */
@Component
public class GuestOwnerEventListeners {

    private final GuestVisibilityChangedPublisher publisher;

    public GuestOwnerEventListeners(GuestVisibilityChangedPublisher publisher) {
        this.publisher = publisher;
    }

    @EventListener
    public void onErasure(AccountErasure.Requested e) {
        GuestPurge.user(publisher, e.userId());
    }

    @EventListener
    public void onPrivacy(AccountPrivacyService.PrivacySwitched e) {
        GuestPurge.user(publisher, e.userId());
    }
}
