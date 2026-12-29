package ak.dev.nibras.app.user.privacy;

import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Purges pending follow requests older than {@code nibras.privacy.follow-requests.ttl-days} (0 = never, the default). */
@Slf4j
@Component
public class FollowRequestSweeper {

    private final AccountPrivacyService privacy;

    public FollowRequestSweeper(AccountPrivacyService privacy) { this.privacy = privacy; }

    @Scheduled(cron = "${nibras.privacy.follow-requests.sweep-cron:0 40 3 * * *}")
    public void sweep() {
        try {
            int n = privacy.purgeExpired();
            if (n > 0) log.info("[PRIVACY] purged {} expired follow request(s)", n);
        } catch (Exception e) {
            log.warn("[PRIVACY] follow-request sweep failed: {}", e.getMessage());
        }
    }
}
