package ak.dev.nibras.app.moderation.service;

import ak.dev.nibras.app.moderation.enums.ModerationStatus;

import java.time.LocalDateTime;
import java.util.UUID;

/**
 * What the pipeline decided about one submission, returned synchronously to the
 * content service that submitted it.
 *
 * <p>Callers act on exactly three questions: may I publish this now
 * ({@link #approved()}), must I refuse it ({@link #rejected()}), or should I
 * persist it held and let the applier finish later ({@link #held()}).</p>
 *
 * @param status       terminal or held state of the unit
 * @param caseId       the {@code moderation_cases} row, null when moderation is
 *                     off for this entity type and nothing was recorded
 * @param topLabel     which label drove the verdict
 * @param topScore     that label's probability
 * @param blocklistHit deny-list term that matched, if any
 * @param reasonCode   {@code BLOCKLIST}, {@code MODEL}, {@code SLA_BREACH},
 *                     {@code DISABLED}, {@code NO_TEXT}, {@code ADMIN}
 * @param holdDeadline when the SLA sweeper will force a fallback verdict
 * @param text         what text moderation v2 adds (decision id, message key, limited, ...), or null when v2 did not decide this
 *                     (the old pipeline, or v2 off for this surface); nothing in it is a score, a word or a reason
 */
public record ModerationOutcome(ModerationStatus status,
                                UUID caseId,
                                String topLabel,
                                double topScore,
                                String blocklistHit,
                                String reasonCode,
                                LocalDateTime holdDeadline,
                                TextExtras text) {

    /**
     * What text moderation v2 says about a unit that it DECIDED (not a shadow decision). {@code messageKey} is a locale key of the apps
     * ({@code mod.hold}, {@code mod.block}, {@code mod.blockName}, {@code mod.nudge}, {@code mod.limited}); {@code hint} is {@code mod.nudgeSent} for a
     * chat nudge; {@code appealable} is false for an escalation; {@code escalated} stays on the server.
     */
    public record TextExtras(UUID decisionId, String messageKey, boolean appealable, boolean limited, boolean supportCard, String hint, boolean escalated,
                             String surface) {
    }

    /** The shape every existing caller and test uses: no v2 extras. */
    public ModerationOutcome(ModerationStatus status, UUID caseId, String topLabel, double topScore, String blocklistHit, String reasonCode,
                             LocalDateTime holdDeadline) {
        this(status, caseId, topLabel, topScore, blocklistHit, reasonCode, holdDeadline, null);
    }

    public ModerationOutcome withText(TextExtras extras) {
        return new ModerationOutcome(status, caseId, topLabel, topScore, blocklistHit, reasonCode, holdDeadline, extras);
    }

    /** The text of this unit is shown only to its author with a "limited" note (v2 {@code limit}). */
    public boolean limited() {
        return text != null && text.limited();
    }

    public UUID decisionId() {
        return text == null ? null : text.decisionId();
    }

    public String messageKey() {
        return text == null ? null : text.messageKey();
    }

    public boolean appealable() {
        return text != null && text.appealable();
    }

    public boolean supportCard() {
        return text != null && text.supportCard();
    }

    public String hint() {
        return text == null ? null : text.hint();
    }

    public static final String REASON_BLOCKLIST = "BLOCKLIST";
    public static final String REASON_MODEL = "MODEL";
    public static final String REASON_SLA_BREACH = "SLA_BREACH";
    public static final String REASON_DISABLED = "DISABLED";
    public static final String REASON_NO_TEXT = "NO_TEXT";
    public static final String REASON_ADMIN = "ADMIN";
    /** Decided by text moderation v2 (docs/moderation/); the old scorer did not see these fields. */
    public static final String REASON_TEXT_V2 = "TEXT_V2";
    public static final String REASON_INFERENCE_DOWN = "INFERENCE_UNAVAILABLE";

    /** Moderation is off for this type, or the submission carried no text at all. */
    public static ModerationOutcome passthrough(String reasonCode) {
        return new ModerationOutcome(ModerationStatus.APPROVED, null, null, 0, null, reasonCode, null);
    }

    public boolean approved() {
        return status == ModerationStatus.APPROVED;
    }

    public boolean rejected() {
        return status == ModerationStatus.REJECTED;
    }

    /** Written but not published: PENDING (verdict still coming) or IN_REVIEW (waiting on a human). */
    public boolean held() {
        return status == ModerationStatus.PENDING || status == ModerationStatus.IN_REVIEW;
    }

    /**
     * The {@code posts_by_id.status} string for Cassandra surfaces that already
     * gate on a raw status column. {@code PENDING_REVIEW} and {@code REJECTED}
     * are both already in {@code GlobalSearchService.DEAD_STATUSES}, so search
     * hides them without any further wiring.
     */
    public String postStatus() {
        return switch (status) {
            case APPROVED -> "PUBLISHED";
            case REJECTED -> "REJECTED";
            case PENDING, IN_REVIEW -> "PENDING_REVIEW";
        };
    }
}
