package ak.dev.nibras.app.sharing;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * {@code nibras.share.*}. Every identifier that belongs to the owner (domain, signing fingerprint, Apple team id) is a
 * PLACEHOLDER until the owner provides it — the verification files published from here are only valid for staging then.
 */
@Getter @Setter
@Component
@ConfigurationProperties(prefix = "nibras.share")
public class ShareProperties {
    /** Public web origin used in every link and preview ({@code nibras.example} is a placeholder). */
    private String webDomain = "https://nibras.example";
    /** Custom URL scheme opened by "Open in app" (mobile app.json {@code scheme}). */
    private String appScheme = "ikamobileapp";
    private int tokenLength = ShareTokens.DEFAULT_LENGTH;
    private int maxRecipients = 10;
    private int ratePerMinute = 30;
    private int dedupeMinutes = 10;
    /** Phase 3 (owner decision 13): QR codes are off until switched on. */
    private boolean qrEnabled = false;

    private Android android = new Android();
    private Ios ios = new Ios();
    private Store store = new Store();

    @Getter @Setter public static class Android {
        private String packageName = "com.ika.mobile";
        /** Release signing certificate SHA-256 fingerprints, "AA:BB:…". PLACEHOLDER until the owner provides it. */
        private List<String> sha256 = new ArrayList<>(List.of("00:00:00:00:00:00:00:00:00:00:00:00:00:00:00:00:00:00:00:00:00:00:00:00:00:00:00:00:00:00:00:00"));
    }
    @Getter @Setter public static class Ios {
        private String teamId = "TEAMID0000";
        private String bundleId = "com.ika.mobile";
    }
    @Getter @Setter public static class Store {
        private String android = "https://play.google.com/store/apps/details?id=com.ika.mobile";
        private String ios = "https://apps.apple.com/app/nibras/id0000000000";
    }

    public String base() { return webDomain == null ? "" : webDomain.replaceAll("/+$", ""); }
}
