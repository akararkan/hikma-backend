package ak.dev.nibras.app.moderation.text.service;

import ak.dev.nibras.app.moderation.text.store.StrikeStore;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.temporal.ChronoUnit;
import java.util.UUID;

/**
 * The strike lifecycle of BRIEF 5.7. A decision with {@code strike = after_review} makes a {@code pending} strike; a reviewer who UPHOLDS makes it
 * {@code active} (it starts now and ends after the strike period, default 90 days, from the config); an overturn makes it {@code cancelled} (kept,
 * not deleted). A decision with {@code strike = now} (child safety) is {@code active} at once (written by the pipeline). Three active strikes raise
 * a level by one (inside {@code decideText}); nothing here suspends or bans anybody.
 */
@Service
public class TextStrikeService {

    private final StrikeStore store;
    private final TextConfigService config;
    private final Clock clock;

    @Autowired
    public TextStrikeService(StrikeStore store, TextConfigService config) {
        this(store, config, Clock.systemUTC());
    }

    public TextStrikeService(StrikeStore store, TextConfigService config, Clock clock) {
        this.store = store;
        this.config = config;
        this.clock = clock;
    }

    /** A person confirmed the decision: a pending strike becomes active now. True when one was activated. */
    public boolean upheld(UUID decisionId) {
        var now = clock.instant();
        return store.activate(decisionId, now, now.plus(config.view().strikeDays(), ChronoUnit.DAYS));
    }

    /** The decision was overturned (a review or an appeal): the strike is cancelled. True when there was one to cancel. */
    public boolean overturned(UUID decisionId) {
        return store.cancel(decisionId);
    }

    public long activeCount(UUID userId) {
        return store.activeCount(userId, clock.instant());
    }
}
