package ak.dev.nibras.app.moderation.text.service;

import ak.dev.nibras.app.settings.safety.service.StrikeService;
import org.springframework.stereotype.Component;

import java.util.UUID;

@Component
public class SpringStrikeCounter implements StrikeCounter {

    private final StrikeService strikes;

    public SpringStrikeCounter(StrikeService strikes) {
        this.strikes = strikes;
    }

    @Override
    public long activeCount(UUID userId) {
        return strikes.activeCount(userId);
    }
}
