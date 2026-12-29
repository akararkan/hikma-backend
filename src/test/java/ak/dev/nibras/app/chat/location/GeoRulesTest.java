package ak.dev.nibras.app.chat.location;

import ak.dev.nibras.app.chat.location.GeoRules.Position;
import ak.dev.nibras.app.chat.location.GeoRules.UpdateVerdict;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

class GeoRulesTest {

    @Test void validatesRangesAndRejectsNonNumbers() {
        assertThat(GeoRules.validate(36.19, 44.01, 12.0)).isNull();
        assertThat(GeoRules.validate(90.0, 180.0, 0.0)).isNull();
        assertThat(GeoRules.validate(-90.0, -180.0, null)).isNull();
        assertThat(GeoRules.validate(90.0001, 0.0, null)).isEqualTo(GeoRules.INVALID_COORDINATES);
        assertThat(GeoRules.validate(0.0, 180.01, null)).isEqualTo(GeoRules.INVALID_COORDINATES);
        assertThat(GeoRules.validate(null, 1.0, null)).isEqualTo(GeoRules.INVALID_COORDINATES);
        assertThat(GeoRules.validate(Double.NaN, 1.0, null)).isEqualTo(GeoRules.INVALID_COORDINATES);
        assertThat(GeoRules.validate(1.0, Double.POSITIVE_INFINITY, null)).isEqualTo(GeoRules.INVALID_COORDINATES);
        assertThat(GeoRules.validate(1.0, 1.0, -0.1)).isEqualTo(GeoRules.INVALID_ACCURACY);
        assertThat(GeoRules.validate(1.0, 1.0, Double.NaN)).isEqualTo(GeoRules.INVALID_ACCURACY);
    }

    @Test void approximateRoundingIsAboutOneHundredMetres() {
        double lat = 36.191234567, lng = 44.009876543;
        double rl = GeoRules.round(lat, 3), ro = GeoRules.round(lng, 3);
        assertThat(rl).isEqualTo(36.191);
        assertThat(ro).isEqualTo(44.010);
        assertThat(GeoRules.distanceMeters(lat, lng, rl, ro)).isLessThan(160);
        assertThat(GeoRules.round(1.2345, 0)).isEqualTo(1.0);
    }

    @Test void haversineMatchesKnownDistances() {
        // Erbil → Baghdad ≈ 330 km; one degree of latitude ≈ 111.2 km
        assertThat(GeoRules.distanceMeters(36.19, 44.01, 33.31, 44.36) / 1000).isBetween(315.0, 345.0);
        assertThat(GeoRules.distanceMeters(0, 0, 1, 0)).isCloseTo(111_195, within(150.0));
        assertThat(GeoRules.distanceMeters(10, 10, 10, 10)).isZero();
    }

    private static Position p(double lat, double lng, long t) { return new Position(lat, lng, 10.0, t); }

    @Test void theFirstUpdateOnlyHasToBeValid() {
        assertThat(GeoRules.checkUpdate(null, p(36, 44, 0), 10, 1000)).isEqualTo(UpdateVerdict.ACCEPT);
        assertThat(GeoRules.checkUpdate(null, p(99, 44, 0), 10, 1000)).isEqualTo(UpdateVerdict.INVALID);
    }

    @Test void neverFasterThanTheMinimumInterval() {
        Position a = p(36.0, 44.0, 0);
        assertThat(GeoRules.checkUpdate(a, p(36.0, 44.0001, 9_999), 10, 1000)).isEqualTo(UpdateVerdict.TOO_SOON);
        assertThat(GeoRules.checkUpdate(a, p(36.0, 44.0001, 10_000), 10, 1000)).isEqualTo(UpdateVerdict.ACCEPT);
    }

    @Test void impossibleJumpsAreDropped() {
        Position a = p(36.0, 44.0, 0);
        // 1 degree of latitude (111 km) in 20 s is 20 000 km/h
        assertThat(GeoRules.checkUpdate(a, p(37.0, 44.0, 20_000), 10, 1000)).isEqualTo(UpdateVerdict.IMPOSSIBLE_JUMP);
        // a car at ~100 km/h for 60 s (≈1.7 km) is fine
        assertThat(GeoRules.checkUpdate(a, p(36.015, 44.0, 60_000), 10, 1000)).isEqualTo(UpdateVerdict.ACCEPT);
        // an aeroplane ~900 km/h is under the 1000 km/h bar
        assertThat(GeoRules.checkUpdate(a, p(36.0, 44.0 + (900.0 / 111.0 / 3.0) , 20 * 60_000L), 10, 1000)).isEqualTo(UpdateVerdict.ACCEPT);
    }

    @Test void onlyTheThreeSpecDurationsAreAllowed() {
        List<Integer> allowed = List.of(900, 3600, 28800);
        assertThat(GeoRules.isAllowedLiveDuration(900, allowed)).isTrue();
        assertThat(GeoRules.isAllowedLiveDuration(3600, allowed)).isTrue();
        assertThat(GeoRules.isAllowedLiveDuration(28800, allowed)).isTrue();
        assertThat(GeoRules.isAllowedLiveDuration(600, allowed)).isFalse();
        assertThat(GeoRules.isAllowedLiveDuration(86_400, allowed)).isFalse();
    }

    @Test void freshnessGoesFreshThenStaleThenUnavailable() {
        long now = 1_000_000;
        assertThat(GeoRules.freshness(now - 30_000, now, 120)).isEqualTo(GeoRules.Freshness.FRESH);
        assertThat(GeoRules.freshness(now - 120_000, now, 120)).isEqualTo(GeoRules.Freshness.FRESH);
        assertThat(GeoRules.freshness(now - 180_000, now, 120)).isEqualTo(GeoRules.Freshness.STALE);
        assertThat(GeoRules.freshness(now - 241_000, now, 120)).isEqualTo(GeoRules.Freshness.UNAVAILABLE);
    }
}
