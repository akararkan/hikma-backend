package ak.dev.nibras.app.feed.social;

import ak.dev.nibras.app.feed.store.ProfileVisitStore;
import ak.dev.nibras.app.security.SecurityUtils;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.stereotype.Service;

import java.util.UUID;

/**
 * Records "the signed-in viewer opened this profile" off the request thread. Best-effort by design: a ranking nudge
 * must never slow or fail a profile read, so every problem is swallowed (debug-logged).
 */
@Slf4j
@Service
public class ProfileVisitRecorder {

    private final ProfileVisitStore store;
    private final ThreadPoolTaskExecutor taskExecutor;

    public ProfileVisitRecorder(ProfileVisitStore store, ThreadPoolTaskExecutor taskExecutor) {
        this.store = store; this.taskExecutor = taskExecutor;
    }

    /** Resolves the viewer from the security context (anonymous callers are ignored). */
    public void onProfileViewed(UUID target) {
        UUID viewer = SecurityUtils.getCurrentUserId().orElse(null);
        if (viewer == null || target == null || viewer.equals(target)) return;
        try {
            taskExecutor.execute(() -> {
                try { store.record(viewer, target); }
                catch (Exception e) { log.debug("[FEED] profile visit not recorded: {}", e.getMessage()); }
            });
        } catch (Exception e) {
            log.debug("[FEED] profile visit not queued: {}", e.getMessage());     // executor saturated: drop, never block a read
        }
    }
}
