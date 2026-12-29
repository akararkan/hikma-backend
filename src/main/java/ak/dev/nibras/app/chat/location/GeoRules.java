package ak.dev.nibras.app.chat.location;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.List;

/**
 * Pure geometry and validation rules for shared locations (spec §6.3, §6.4, §6.6). No framework, no I/O, and —
 * deliberately — no logging: coordinates are personal data and never reach a log line.
 */
public final class GeoRules {

    private GeoRules() {}

    public static final String INVALID_COORDINATES = "LOCATION_INVALID_COORDINATES";
    public static final String INVALID_ACCURACY    = "LOCATION_INVALID_ACCURACY";

    private static final double EARTH_RADIUS_M = 6_371_008.8;

    /** One reported position. {@code epochMs} is the SERVER receive time (never the client's clock). */
    public record Position(double lat, double lng, Double accuracyM, long epochMs) {}

    public enum UpdateVerdict { ACCEPT, TOO_SOON, IMPOSSIBLE_JUMP, INVALID }

    /** @return null when valid, otherwise a stable error code. NaN and infinities are invalid. */
    public static String validate(Double lat, Double lng, Double accuracyM) {
        if (lat == null || lng == null || lat.isNaN() || lng.isNaN() || lat.isInfinite() || lng.isInfinite()
                || lat < -90.0 || lat > 90.0 || lng < -180.0 || lng > 180.0) return INVALID_COORDINATES;
        if (accuracyM != null && (accuracyM.isNaN() || accuracyM.isInfinite() || accuracyM < 0)) return INVALID_ACCURACY;
        return null;
    }

    /** Three decimals ≈ 110 m of latitude (§6.6). HALF_EVEN keeps the rounding unbiased. */
    public static double round(double v, int decimals) {
        return BigDecimal.valueOf(v).setScale(Math.max(0, decimals), RoundingMode.HALF_EVEN).doubleValue();
    }

    /** Great-circle distance (haversine), metres. */
    public static double distanceMeters(double lat1, double lng1, double lat2, double lng2) {
        double p1 = Math.toRadians(lat1), p2 = Math.toRadians(lat2);
        double dp = p2 - p1, dl = Math.toRadians(lng2 - lng1);
        double a = Math.sin(dp / 2) * Math.sin(dp / 2) + Math.cos(p1) * Math.cos(p2) * Math.sin(dl / 2) * Math.sin(dl / 2);
        return 2 * EARTH_RADIUS_M * Math.asin(Math.min(1.0, Math.sqrt(a)));
    }

    /** Implied speed in km/h between two reports; {@code +Infinity} when the clock did not advance. */
    public static double speedKmh(Position a, Position b) {
        double seconds = (b.epochMs() - a.epochMs()) / 1000.0;
        double metres = distanceMeters(a.lat(), a.lng(), b.lat(), b.lng());
        if (seconds <= 0) return metres == 0 ? 0 : Double.POSITIVE_INFINITY;
        return (metres / seconds) * 3.6;
    }

    /**
     * Decides whether a live update is accepted (§6.4 update rate, §6.6 impossible jumps). The first update of a
     * session ({@code prev == null}) only has to be valid.
     */
    public static UpdateVerdict checkUpdate(Position prev, Position next, int minIntervalSeconds, double maxSpeedKmh) {
        if (validate(next.lat(), next.lng(), next.accuracyM()) != null) return UpdateVerdict.INVALID;
        if (prev == null) return UpdateVerdict.ACCEPT;
        if (next.epochMs() - prev.epochMs() < minIntervalSeconds * 1000L) return UpdateVerdict.TOO_SOON;
        if (speedKmh(prev, next) > maxSpeedKmh) return UpdateVerdict.IMPOSSIBLE_JUMP;
        return UpdateVerdict.ACCEPT;
    }

    public static boolean isAllowedLiveDuration(int seconds, List<Integer> allowed) {
        return allowed != null && allowed.contains(seconds);
    }

    public enum Freshness { FRESH, STALE, UNAVAILABLE }

    /**
     * What the viewer should see: {@code FRESH}; {@code STALE} ("Updated 3 min ago", grey) after
     * {@code staleAfterSeconds}; {@code UNAVAILABLE} ("Location unavailable") when the last update is older than
     * twice that and the session has not ended (§6.4).
     */
    public static Freshness freshness(long lastUpdateEpochMs, long nowEpochMs, int staleAfterSeconds) {
        long age = nowEpochMs - lastUpdateEpochMs;
        if (age <= staleAfterSeconds * 1000L) return Freshness.FRESH;
        if (age <= staleAfterSeconds * 2000L) return Freshness.STALE;
        return Freshness.UNAVAILABLE;
    }
}
