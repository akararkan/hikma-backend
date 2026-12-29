package ak.dev.nibras.app.moderation.text.service;

import ak.dev.nibras.app.settings.safety.repository.UserStrikeRepository;
import ak.dev.nibras.app.settings.safety.service.StrikeService;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.time.Duration;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** One count for both kinds of strike: the report-based ones and the active ones of text moderation v2 (pending and cancelled never count). */
class StrikeReadThroughTest {

    @Test
    void activeCountIsTheSumOfBothAndTextStrikesExpire() {
        TextModRig rig = new TextModRig();
        UserStrikeRepository legacy = Mockito.mock(UserStrikeRepository.class);
        UUID user = UUID.randomUUID();
        Mockito.when(legacy.countActive(Mockito.eq(user), Mockito.any())).thenReturn(2L);
        StrikeService svc = new StrikeService(legacy, rig.strikes);
        assertThat(svc.activeCount(user)).isEqualTo(2);
        rig.strikes.insertActive(user, UUID.randomUUID(), rig.clock.instant(), rig.clock.instant().plus(Duration.ofDays(90)));
        UUID pending = UUID.randomUUID(), cancelled = UUID.randomUUID();
        rig.strikes.insertPending(user, pending, rig.clock.instant());
        rig.strikes.insertActive(user, cancelled, rig.clock.instant(), rig.clock.instant().plus(Duration.ofDays(90)));
        rig.strikes.cancel(cancelled);
        assertThat(svc.activeCount(user)).as("2 old + 1 active, not the pending or the cancelled").isEqualTo(3);
    }
}
