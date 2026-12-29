package ak.dev.nibras.app.notify;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

/** Feature flags of the notifications / share / links work (all default ON; senders to real providers default OFF). */
@Component
public class NotificationFeatureGuard {

    @Value("${nibras.notifications.v2.enabled:true}") private boolean notifications;
    @Value("${nibras.share.enabled:true}")            private boolean share;
    @Value("${nibras.links.pages.enabled:true}")      private boolean linkPages;

    public boolean notificationsEnabled() { return notifications; }
    public boolean shareEnabled()         { return share; }
    public boolean linkPagesEnabled()     { return linkPages; }

    public void requireNotifications() { if (!notifications) throw off(); }
    public void requireShare()         { if (!share) throw off(); }

    private static RuntimeException off() {
        return NscErrors.of(HttpStatus.NOT_FOUND, NscErrors.FEATURE_DISABLED, NscErrors.FEATURE_DISABLED_MSG);
    }
}
