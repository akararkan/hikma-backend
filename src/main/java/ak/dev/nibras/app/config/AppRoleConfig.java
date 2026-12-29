package ak.dev.nibras.app.config;

import jakarta.annotation.PostConstruct;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Configuration;

/** Reads {@code nibras.role} once, logs it, and refuses inconsistent role / worker combinations at startup. */
@Slf4j
@Configuration
public class AppRoleConfig {

    private final String raw;
    private final boolean videoWorkerEnabled;

    public AppRoleConfig(@Value("${nibras.role:all}") String raw, @Value("${nibras.video.worker.enabled:false}") boolean videoWorkerEnabled) {
        this.raw = raw;
        this.videoWorkerEnabled = videoWorkerEnabled;
    }

    @PostConstruct
    void validate() {
        AppRole role = AppRole.of(raw);
        role.validate(videoWorkerEnabled);
        log.info("[ROLE] nibras.role={} (video worker consumers: {})", role, videoWorkerEnabled);
    }
}
