package ak.dev.nibras.app.feed.reels.viewer;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * Reels viewer settings ({@code nibras.reels.*}). Every number is a starting value (spec §13, owner decisions);
 * see docs/feed/REELS_VIEWER.md.
 */
@Component
@Getter
@Setter
@ConfigurationProperties(prefix = "nibras.reels")
public class ReelViewerProperties {

    /**
     * Public origin of share links ({@code {base}/reels/{id}}). The backend serves that path as a small HTML page
     * with link-preview tags (crawlers) that sends people on to the web app; in production route {@code /reels/*}
     * (or {@code /r/*}) on this origin to the backend.
     */
    private String publicBaseUrl = "http://localhost:8080";
    /** Where the share page sends browsers: the web app's own reel route ({@code {webAppUrl}/reels/{id}}). */
    private String webAppUrl = "http://localhost:5173";
    /** App deep-link scheme opened by the share page ("Open in app"); mobile app.json {@code scheme}. */
    private String appScheme = "ikamobileapp";

    private Repost repost = new Repost();
    private Comments comments = new Comments();
    private Names names = new Names();
    private Limits limits = new Limits();
    private Translation translation = new Translation();

    @Getter @Setter
    public static class Repost {
        /** Owner decision §13.4. */
        private boolean enabled = true;
    }

    @Getter @Setter
    public static class Comments {
        /** A comment author may edit within this window (spec §7.1 "edit within a time limit"). */
        private int editWindowMinutes = 15;
        private int maxLength = 500;
        private int maxPinned = 1;
        private int maxRestrictedWords = 100;
    }

    @Getter @Setter
    public static class Names {
        /** Display names are limited in grapheme clusters, not code units (§3.2). */
        private int displayNameMaxGraphemes = 50;
        /** STRIP a trailing fake badge (✓ ✔ ✅ 🔵 …) or REJECT the save. */
        private String fakeBadgePolicy = "STRIP";
        /** A handle may change once per this many days (§3.2 impersonation). */
        private int handleChangeDays = 14;
        /** The old handle stays reserved for its previous owner this long. */
        private int handleReserveDays = 30;
    }

    @Getter @Setter
    public static class Limits {
        /** Like / save / repost toggles per user per minute (spam taps and bots). */
        private int actionsPerMinute = 60;
        private int sharesPerMinute = 20;
        /** At most this many chats per share action (spec §7.2, chat forward cap). */
        private int maxShareTargets = 5;
        /** Reels pinned to a profile. */
        private int maxPinned = 3;
        /** Idempotency-Key replay window. */
        private int idempotencyHours = 24;
    }

    @Getter @Setter
    public static class Translation {
        /** Owner decision §13.9: no provider is configured, so translation answers 501. */
        private boolean enabled = false;
        private String provider = "NONE";
    }
}
