package ak.dev.nibras.app.signup;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.util.Set;

/**
 * Binds {@code app.signup.*} (docs/signup/PHASE0_REPORT.md, assumptions A3, A5, A7).
 *
 * <p>Nothing here is a secret. The pepper for number HMACs is the existing {@code CONTACT_PEPPER}; the pepper for code hashes is the existing
 * {@code OTP_PEPPER}.</p>
 */
@Component
@Getter
@Setter
@ConfigurationProperties(prefix = "app.signup")
public class SignupProperties {

    /**
     * Development only: return the one-time code in the {@code X-Dev-Code} response header of {@code POST /signup/phone} so the flow can be
     * tried without an SMS provider. Refused at start-up unless a dev/local profile is active. Never logged. Default off.
     */
    private boolean devEchoCode = false;

    /**
     * Whether the {@code X-Forwarded-For} header may be used for the per-IP code limit. Off by default: the socket address is used. Turn on only
     * behind a proxy you run that APPENDS the address it saw (then the last entry, the one that proxy added, is used; never the first, which the
     * client can set).
     */
    private boolean trustForwardedFor = false;

    /** Countries (ISO 3166 alpha-2) a one-time code may be sent to. A number from any other country gets the neutral "not available" answer. */
    private Set<String> allowedRegions = Set.of(
            "IQ", "TR", "SY", "IR", "JO", "LB", "SA", "AE", "KW", "QA", "BH", "OM", "YE", "EG", "PS",
            "DE", "SE", "NL", "GB", "US", "CA", "FR", "AT", "NO", "DK", "FI", "CH", "BE", "AU");

    /** Codes that may be sent per country per UTC day (SMS-pumping guard). Alert on sends versus verified codes. */
    private int countryDailyBudget = 3000;

    /** What an adult's phone discoverability starts as (decision D3: "everyone"; Settings can change it). */
    private String adultDiscoverDefault = "everyone";

    /** How long an under-13 attempt blocks the number and the device, hours. */
    private int underageCooldownHours = 24;

    /** How long a sign-up session stays valid after its last saved step, minutes. Hard cap is 24 h from the start. */
    private int sessionIdleMinutes = 60;
}
