package ak.dev.nibras.app.user.privacy;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/** Private accounts and follow requests (docs/privacy/PRIVATE_ACCOUNTS.md). Bound from {@code nibras.privacy.*}. */
@Component
@Getter
@Setter
@ConfigurationProperties(prefix = "nibras.privacy")
public class PrivateAccountProperties {

    /** Master switch for ENFORCEMENT. With false, accounts can still be set private but nothing is hidden. */
    private boolean enforce = true;
    private FollowRequests followRequests = new FollowRequests();
    /** How long an instance trusts its "are there any private accounts at all?" fast path, in seconds. */
    private int anyPrivateCacheSeconds = 10;
    /**
     * Who may read a user's reaction history ({@code GET /posts/users/{id}/reactions}): {@code OWNER_ONLY} (default,
     * the safe choice) or {@code ACCOUNT_PRIVACY} (anyone for public accounts, approved followers for private ones —
     * the pre-PA-B behaviour for public accounts). Saved posts are ALWAYS owner-only: saves are private bookmarks.
     */
    private String reactionsList = "OWNER_ONLY";

    @Getter @Setter
    public static class FollowRequests {
        /** New requests one user may create per hour. */
        private int ratePerHour = 60;
        /** Pending requests older than this are purged by the sweeper; 0 = never expire. */
        private int ttlDays = 0;
        /** Default for new settings rows: approve pending requests when the account switches to public. */
        private boolean autoApproveOnPublicDefault = true;
        /** Page size cap for request lists. */
        private int maxPageSize = 50;
    }
}
