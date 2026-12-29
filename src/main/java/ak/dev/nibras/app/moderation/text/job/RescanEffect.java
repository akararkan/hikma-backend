package ak.dev.nibras.app.moderation.text.job;

import ak.dev.nibras.app.moderation.text.service.TextModerationService;

/**
 * What a RAISED decision does to the item it was made about (hide it, hold it, blur it). One bean per kind of item; the rescan lane never lowers an
 * action by itself, so there is no "lower" here.
 */
public interface RescanEffect {

    boolean supports(String entityType);

    void raise(String entityType, String entityRef, TextModerationService.Verdict verdict);

    /**
     * A person overturned a decision that this effect applied or that the item carries: a LIMIT (the flag is cleared) or a HOLD with no moderation case
     * (a late hold from the rescan lane, which no applier can release). {@code action} is the decision's action. A hold WITH a case is published by the
     * case applier and never reaches here. The default does nothing.
     */
    default void release(String entityType, String entityRef, String action) {
    }
}
