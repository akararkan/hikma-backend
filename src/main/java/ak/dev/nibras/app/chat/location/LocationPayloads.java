package ak.dev.nibras.app.chat.location;

import ak.dev.nibras.app.chat.attachments.ChatMediaProperties;
import ak.dev.nibras.app.chat.dto.request.LocationDto;
import ak.dev.nibras.app.common.exception.BadRequestException;

import java.util.Map;

/**
 * Normalises the payload of a STATIC location message before it is stored (spec §6.3, §6.6): validates the
 * coordinates, applies the mock-location policy, rounds an "approximate" share to ~100 m and strips hidden
 * characters from the place name and address. Nothing here ever logs a coordinate.
 */
public final class LocationPayloads {

    private LocationPayloads() {}

    public static LocationDto prepareStatic(LocationDto in, ChatMediaProperties.Location cfg) {
        if (in == null) throw bad(GeoRules.INVALID_COORDINATES, "A location is required.", "chat.location.invalid");
        String err = GeoRules.validate(in.getLatitude(), in.getLongitude(), in.getAccuracyMeters());
        if (err != null) throw bad(err, "That location is not valid.", "chat.location.invalid");
        if (Boolean.TRUE.equals(in.getMocked()) && "BLOCK".equals(cfg.getMockPolicy())) {
            throw bad("LOCATION_MOCKED", "A spoofed location can't be shared.", "chat.location.mocked");
        }
        LocationDto out = new LocationDto();
        boolean approx = Boolean.TRUE.equals(in.getApproximate());
        out.setLatitude(approx ? GeoRules.round(in.getLatitude(), cfg.getApproximateDecimals()) : in.getLatitude());
        out.setLongitude(approx ? GeoRules.round(in.getLongitude(), cfg.getApproximateDecimals()) : in.getLongitude());
        out.setAccuracyMeters(in.getAccuracyMeters());
        if (approx) out.setApproximate(true);
        if (Boolean.TRUE.equals(in.getMocked())) out.setUnverified(true);
        out.setName(TextHygiene.clean(in.getName(), 120));
        out.setAddress(TextHygiene.clean(in.getAddress(), 200));
        out.setLive(false);                                        // a static pin never moves afterwards
        return out;
    }

    private static BadRequestException bad(String code, String msg, String i18nKey) {
        return new BadRequestException(msg, code, Map.of("i18nKey", i18nKey));
    }
}
