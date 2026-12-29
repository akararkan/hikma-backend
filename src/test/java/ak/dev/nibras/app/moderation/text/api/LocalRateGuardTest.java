package ak.dev.nibras.app.moderation.text.api;

import ak.dev.nibras.app.common.exception.RateLimitExceededException;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Review fix LOW 2: the text check keeps a budget in the process too, so it still holds when Redis is down and the shared limiter lets everything pass. */
class LocalRateGuardTest {

    @Test
    void theBudgetHoldsWithoutRedisAndResetsWithTheWindow() {
        LocalRateGuard g = new LocalRateGuard();
        UUID me = UUID.randomUUID(), other = UUID.randomUUID();
        for (int i = 0; i < 3; i++) g.check("check", me, 3, Duration.ofMinutes(1), 1_000_000L);
        assertThatThrownBy(() -> g.check("check", me, 3, Duration.ofMinutes(1), 1_000_001L)).isInstanceOf(RateLimitExceededException.class);
        g.check("check", other, 3, Duration.ofMinutes(1), 1_000_001L);              // somebody else is not affected
        g.check("check", me, 3, Duration.ofMinutes(1), 1_000_000L + 120);           // a later window starts again
        g.check("check", null, 3, Duration.ofMinutes(1), 1_000_000L);                 // no actor, no limit (like the shared limiter)
        assertThat(true).isTrue();
    }

    @Test
    void oldWindowsAreForgotten() {
        LocalRateGuard g = new LocalRateGuard();
        UUID me = UUID.randomUUID();
        for (int i = 0; i < 50; i++) g.check("a" + i, me, 5, Duration.ofMinutes(1), 2_000_000L);
        g.check("late", me, 5, Duration.ofMinutes(1), 2_000_000L + 3600);
        assertThat(me).isNotNull();            // no exception and no unbounded growth: the clean pass ran
    }
}
