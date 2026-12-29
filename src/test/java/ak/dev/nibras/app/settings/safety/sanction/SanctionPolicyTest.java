package ak.dev.nibras.app.settings.safety.sanction;

import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class SanctionPolicyTest {

    private static final LocalDateTime NOW = LocalDateTime.of(2026, 12, 19, 12, 0);

    private static UserSanction s(SanctionType type, int startedHoursAgo, Integer lastsHours, boolean lifted) {
        LocalDateTime start = NOW.minusHours(startedHoursAgo);
        return UserSanction.builder().type(type).startsAt(start)
                .endsAt(lastsHours == null ? null : start.plusHours(lastsHours))
                .liftedAt(lifted ? NOW.minusMinutes(5) : null).build();
    }

    @Test
    void noSanctionsNoRestrictions() {
        assertThat(SanctionPolicy.restrictionsOf(List.of(), NOW)).isEqualTo(SanctionPolicy.Restrictions.NONE);
    }

    @Test
    void warningsRestrictNothing() {
        assertThat(SanctionPolicy.restrictionsOf(List.of(s(SanctionType.WARNING, 1, null, false)), NOW))
                .isEqualTo(SanctionPolicy.Restrictions.NONE);
    }

    @Test
    void theLongestSanctionOfEachKindWins() {
        var r = SanctionPolicy.restrictionsOf(List.of(
                s(SanctionType.SUSPENSION, 1, 24, false),
                s(SanctionType.SUSPENSION, 1, 72, false),
                s(SanctionType.POSTING_RESTRICTION, 2, 10, false)), NOW);
        assertThat(r.suspendedUntil()).isEqualTo(NOW.minusHours(1).plusHours(72));
        assertThat(r.postingRestrictedUntil()).isEqualTo(NOW.minusHours(2).plusHours(10));
    }

    @Test
    void endedAndLiftedSanctionsNoLongerCount() {
        var r = SanctionPolicy.restrictionsOf(List.of(
                s(SanctionType.SUSPENSION, 48, 24, false),          // ended yesterday
                s(SanctionType.POSTING_RESTRICTION, 1, 24, true)),   // lifted
                NOW);
        assertThat(r).isEqualTo(SanctionPolicy.Restrictions.NONE);
    }

    @Test
    void aBanSuspendsPermanently() {
        var r = SanctionPolicy.restrictionsOf(List.of(
                s(SanctionType.SUSPENSION, 1, 24, false), s(SanctionType.BAN, 1, null, false)), NOW);
        assertThat(r.suspendedUntil()).isEqualTo(SanctionPolicy.PERMANENT);
        assertThat(SanctionPolicy.describeUntil(r.suspendedUntil())).isEqualTo("permanently");
        assertThat(SanctionPolicy.describeUntil(LocalDateTime.of(2026, 12, 26, 10, 0)))
                .isEqualTo("until 26 Dec 2026, 10:00 (UTC)");
    }
}
