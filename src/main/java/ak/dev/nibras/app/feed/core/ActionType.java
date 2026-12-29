package ak.dev.nibras.app.feed.core;

import ak.dev.nibras.app.feed.config.FeedProperties;

/**
 * Engagement actions that can create social context (spec §3.3). Saves, views,
 * hides, reports, profile visits, searches and private sends are deliberately
 * NOT members of this enum — they can never be shown socially (rule 3).
 *
 * <p>{@link #priority} orders the primary action of a story:
 * share &gt; comment &gt; reply &gt; reaction &gt; like. ANSWER only exists on
 * questions and sits between share and comment.</p>
 */
public enum ActionType {
    LIKE(1), REACTION(2), REPLY(3), COMMENT(4), ANSWER(5), SHARE(6);

    private final int priority;

    ActionType(int priority) { this.priority = priority; }

    public int priority() { return priority; }

    public double weight(FeedProperties.Social p, boolean hasCaption) {
        return switch (this) {
            case COMMENT  -> p.getWComment();
            case REPLY    -> p.getWReply();
            case SHARE    -> hasCaption ? p.getWShareCaption() : p.getWShareNoCaption();
            case REACTION -> p.getWReaction();
            case LIKE     -> p.getWLike();
            case ANSWER   -> p.getWAnswer();
        };
    }

    /** True for actions whose text lives in the thread and can become a featured comment. */
    public boolean carriesComment() { return this == COMMENT || this == REPLY || this == ANSWER; }

    public static ActionType parse(String s) {
        try { return valueOf(s.trim().toUpperCase()); } catch (Exception e) { return LIKE; }
    }
}
