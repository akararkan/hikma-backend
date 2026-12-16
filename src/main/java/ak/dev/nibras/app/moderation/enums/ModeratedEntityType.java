package ak.dev.nibras.app.moderation.enums;

import java.time.Duration;
import java.util.Optional;

/**
 * Every content unit that carries user text (MODERATION_ROADMAP.md §2). One
 * pipeline serves all of them; only the hold duration, the inline latency
 * budget and the fallback policy differ per type (§5.3, §20).
 *
 * <p>The constants here are <em>bootstrap</em> defaults. Anything an admin can
 * retune lives in {@code moderation_settings} and is read through
 * {@code ModerationSettingsService} — these values are only what the platform
 * starts with on a fresh database.</p>
 *
 */
public enum ModeratedEntityType {

    //                        inlineBudget      holdCeiling        fallback
    POST(                     Duration.ofSeconds(2),  Duration.ofSeconds(30), FallbackPolicy.FAIL_CLOSED),
    POST_COMMENT(             Duration.ofMillis(500), Duration.ofSeconds(10), FallbackPolicy.FAIL_CLOSED),
    STORY(                    Duration.ofSeconds(1),  Duration.ofSeconds(15), FallbackPolicy.FAIL_OPEN_SHADOW),
    STORY_POLL(               Duration.ofSeconds(1),  Duration.ofSeconds(15), FallbackPolicy.FAIL_OPEN_SHADOW),
    RESEARCH(                 Duration.ofSeconds(5),  Duration.ofSeconds(60), FallbackPolicy.FAIL_CLOSED),
    RESEARCH_COMMENT(         Duration.ofMillis(500), Duration.ofSeconds(10), FallbackPolicy.FAIL_CLOSED),
    QNA_QUESTION(             Duration.ofSeconds(2),  Duration.ofSeconds(30), FallbackPolicy.FAIL_CLOSED),
    QNA_ANSWER(               Duration.ofSeconds(2),  Duration.ofSeconds(30), FallbackPolicy.FAIL_CLOSED),
    CHAT_MESSAGE(             Duration.ofMillis(500), Duration.ofSeconds(10), FallbackPolicy.FAIL_CLOSED),
    /** A group conversation's title/description. */
    CONVERSATION(             Duration.ofSeconds(2),  Duration.ofSeconds(30), FallbackPolicy.FAIL_CLOSED),
    /** Share caption / media alt-text / highlight title — short, low-volume text. */
    CONTENT_ANNOTATION(       Duration.ofMillis(500), Duration.ofSeconds(10), FallbackPolicy.FAIL_CLOSED),
    /**
     * An uploaded image (or video poster frame) flagged into the review queue by
     * the NSFW image scorer (docs/moderation/image-moderation.md). NOT part of
     * the text pipeline: no PENDING hold, no worker, no sweeper — the
     * ImageModerationGate decides synchronously at ingest and only the
     * borderline band lands here, already IN_REVIEW. entityRef = media assetId.
     */
    MEDIA_IMAGE(              Duration.ofSeconds(2),  Duration.ofSeconds(30), FallbackPolicy.FAIL_OPEN_SHADOW);

    private final Duration defaultInlineBudget;
    private final Duration defaultHoldCeiling;
    private final FallbackPolicy defaultFallback;

    ModeratedEntityType(Duration defaultInlineBudget, Duration defaultHoldCeiling,
                        FallbackPolicy defaultFallback) {
        this.defaultInlineBudget = defaultInlineBudget;
        this.defaultHoldCeiling = defaultHoldCeiling;
        this.defaultFallback = defaultFallback;
    }

    /** Timeout budget for the synchronous scoring attempt on the request thread (§5.3). */
    public Duration defaultInlineBudget() {
        return defaultInlineBudget;
    }

    /** Hard ceiling on how long the unit may sit {@code PENDING} (§5.3). */
    public Duration defaultHoldCeiling() {
        return defaultHoldCeiling;
    }

    public FallbackPolicy defaultFallback() {
        return defaultFallback;
    }

    /** Lowercase key used in {@code moderation_settings} and {@code app.moderation.*} yaml. */
    public String key() {
        return name().toLowerCase();
    }

    public static Optional<ModeratedEntityType> parse(String raw) {
        if (raw == null || raw.isBlank()) return Optional.empty();
        try {
            return Optional.of(valueOf(raw.trim().toUpperCase()));
        } catch (IllegalArgumentException ignored) {
            return Optional.empty();
        }
    }
}
