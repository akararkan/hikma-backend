package ak.dev.nibras.app.post.actions;

import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.Collection;

/** Default {@link MediaPurger}: no CDN call exists yet, so it only logs a COUNT (never a key, never a URL). */
@Slf4j
@Component
public class LoggingMediaPurger implements MediaPurger {

    @Override
    public void purge(Collection<String> mediaRefs) {
        if (mediaRefs != null && !mediaRefs.isEmpty()) {
            log.info("[POST-PURGE] {} media reference(s) removed from storage; no CDN purge is configured", mediaRefs.size());
        }
    }
}
