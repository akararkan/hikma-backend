package ak.dev.nibras.app.media.video;

import org.springframework.scheduling.annotation.Scheduled;

import java.util.concurrent.atomic.AtomicInteger;

/** Test double for a scheduled job that lives in the video pipeline's package (see AppRoleTest). */
public class RoleProbeVideoJob {
    public final AtomicInteger runs = new AtomicInteger();

    @Scheduled(fixedDelay = 40)
    public void tick() { runs.incrementAndGet(); }
}
