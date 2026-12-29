package ak.dev.nibras.app.moderation.text.config;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Binds the {@code app.moderation.text.*} block: the <em>bootstrap</em> settings of text moderation v2 (docs/moderation/DESIGN.md).
 * Registered exactly like {@link ak.dev.nibras.app.moderation.ModerationProperties} (a {@code @Component} with
 * {@code @ConfigurationProperties}); the older {@code app.moderation} block ignores this nested key.
 *
 * <p>What an admin changes at run time (the mode of each surface, the roll-out percent, the thresholds, the guard settings, the strike
 * period) is NOT here: it lives in the table {@code mod_text_config} (migration 044) with an audit trail. Nothing in this class decides a
 * moderation outcome; it only says where the model service is, how long to wait for it, and who may use the admin screens.</p>
 *
 * <p>Nothing here may ever be logged: {@link #internalKey} is a secret.</p>
 */
@Component
@Getter
@Setter
@ConfigurationProperties(prefix = "app.moderation.text")
public class TextModProperties {

    /**
     * Master switch. {@code false} turns text moderation v2 off for every surface, whatever {@code mod_text_config} says: nothing is checked
     * by v2, the older pipeline runs as before. The word list is not consulted either. (A per-surface stop is the table's {@code mode}.)
     */
    private boolean enabled = true;

    /** Base URL of the private model service ({@code services/text-model}). Only the API container can reach it. */
    private String modelUrl = "http://localhost:8090";

    /** Shared secret sent as {@code X-Internal-Key} to the model service (at least 32 random characters in production); empty sends no header. */
    private String internalKey = "";

    /** Time to connect to the model service; a longer wait than this is a failure, and a failure means fail open. */
    private long connectTimeoutMs = 200;

    /** The whole preflight (check before posting) may take this long, then fail open. The apps stop waiting at the same time. */
    private long preflightBudgetMs = 700;

    /** A chat send waits this long for the light check, then delivers the message and rescans later. */
    private long chatBudgetMs = 400;

    /** The second-opinion (guard) call, at most once per text. No retry. */
    private long guardBudgetMs = 600;

    /**
     * Show the self-harm care card. Off until the owner supplies the support page (PHASE0 X7): the decision still says {@code supportCard},
     * the API only returns it to the author when this is on.
     */
    private boolean supportCardEnabled = false;

    /**
     * Who may change the roll-out, the thresholds and the word list. Usernames, emails or user ids, comma separated (env
     * {@code APP_MODERATION_TEXT_LEADS}). Empty means every ADMIN (the rule of {@code app.update.release-admins}). See {@link TextModRoles}.
     */
    private List<String> leads = new ArrayList<>();

    /** Who may see priority-1 (child safety) reviews and set a legal hold. Empty means every ADMIN. */
    private List<String> childSafetyReviewers = new ArrayList<>();

    /**
     * Who may resolve reviews and appeals, by language ({@code ckb}, {@code kmr}, {@code ar}, {@code en}, {@code other}); the key {@code *} means
     * every language. An empty map means every ADMIN. Leads are always allowed.
     */
    private Map<String, List<String>> reviewers = new LinkedHashMap<>();

    /**
     * Secret key of the 16-byte text hash kept in decision rows (HMAC-SHA-256, cut to 16 bytes): it lets staff see that the same text came again
     * without being able to read or guess it. MUST be set in production (env {@code MODERATION_TEXT_HASH_KEY}, at least 32 random characters;
     * the server refuses to start with {@code prod} or {@code production} as an active profile and no key). Blank elsewhere = a random key for
     * this run only (hashes then do not match across restarts). Never logged.
     */
    private String hashKey = "";

    /** How long a text copy for human review may stay: at most 30 days (the database refuses more unless {@code legal_hold}). */
    private int reviewRetentionDays = 30;

    /** How long decision rows (no text) are kept before the daily job deletes them (BRIEF decision D11: 12 months). 0 = keep. */
    private int decisionRetentionDays = 365;

    /** Same switch as {@code purge.legacy-case-text}, in the flat spelling {@code app.moderation.text.purge-legacy-case-text} (either one turns the job on). */
    private boolean purgeLegacyCaseText = false;

    /** Old {@code moderation_case_fields.text} rows older than this many days are cleared when the legacy purge is on. */
    private int legacyCaseTextRetentionDays = 30;

    /** The rescan lane ({@code modtext.rescan}) and the nightly rescan of missed items. */
    private boolean rescanEnabled = true;

    private final Purge purge = new Purge();

    /** True when the old raw-text purge is switched on, by either spelling. */
    public boolean legacyCaseTextPurgeOn() {
        return purgeLegacyCaseText || purge.legacyCaseText;
    }

    @Getter
    @Setter
    public static class Purge {
        /** The nightly job that deletes expired text copies in {@code mod_text_review} (at most 30 days, never a legal hold). */
        private boolean reviews = true;
        /**
         * The job that clears the raw text kept by the older pipeline in {@code moderation_case_fields.text} (PHASE0 X13). OFF until the owner
         * and the lawyer decide how long the old rows must be kept.
         */
        private boolean legacyCaseText = false;
    }
}
