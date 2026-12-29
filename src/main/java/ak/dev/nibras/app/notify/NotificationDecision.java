package ak.dev.nibras.app.notify;

/**
 * The ordered "should we send this?" rules of brief §3.3 as ONE pure function (no I/O, no clock): the service gathers
 * {@link Facts}, this class decides. Rules are evaluated in the brief's order and stop at the first "no".
 *
 * <ol>
 *   <li>self · 2. blocked either way · 3. muted actor / conversation · 4. settings (inbox and push are separate)
 *   <li>content visible (approved, not deleted, privacy) · 6. presence · 7. quiet hours / pause
 *   <li>rate limits (hourly per category, daily cap) · 9. aggregation (+ cool-down) · 10. duplicate event id
 * </ol>
 * "No" at rules 1–3, the INBOX switch of 4, 5 or 10 means <b>no inbox row and no push</b>; "no" at the PUSH switch of 4
 * or at 6–9 means the inbox row is still written and only the push is withheld / silenced / folded.
 */
public final class NotificationDecision {

    private NotificationDecision() {}

    public enum PushMode {
        /** Nothing leaves the server. */
        NONE,
        /** Immediate push, sound allowed. */
        NOW,
        /** Delivered without sound/vibration (P0 inside quiet hours). */
        NOW_SILENT,
        /** Over the hourly/daily cap: counted into the summary instead of its own push. */
        FOLDED
    }

    public enum Reason {
        OK, SELF, BLOCKED, ACTOR_MUTED, CONVERSATION_MUTED, INBOX_OFF, NOT_VISIBLE, DUPLICATE,
        PUSH_OFF, PAUSED, PRESENT_IN_THREAD, QUIET_HOURS, RATE_LIMITED, DAILY_CAP, COOLDOWN
    }

    public record Limits(int perHourPerCategory, int dailyCapP1toP3) {
        public static final Limits DEFAULT = new Limits(10, 20);
    }

    /** Everything the rules need; booleans are already resolved by the caller (settings, redis, repositories). */
    public record Facts(
            NotificationCatalogue type,
            boolean self,
            boolean blockedEitherWay,
            boolean actorMuted,
            boolean conversationMuted,
            boolean inboxEnabled,
            boolean pushEnabled,
            boolean contentVisible,
            boolean recipientViewingThread,
            boolean quietHoursActive,
            boolean paused,
            int pushesLastHourInCategory,
            int pushesToday,
            boolean aggregationWindowOpen,
            boolean cooldownActive,
            boolean duplicateEvent) {

        /** A baseline "everything is fine" fact set — tests and callers override single fields via the with-methods. */
        public static Facts ok(NotificationCatalogue type) {
            return new Facts(type, false, false, false, false, true, true, true, false, false, false, 0, 0, false, false, false);
        }
        public Facts withSelf(boolean v)               { return new Facts(type, v, blockedEitherWay, actorMuted, conversationMuted, inboxEnabled, pushEnabled, contentVisible, recipientViewingThread, quietHoursActive, paused, pushesLastHourInCategory, pushesToday, aggregationWindowOpen, cooldownActive, duplicateEvent); }
        public Facts withBlocked(boolean v)            { return new Facts(type, self, v, actorMuted, conversationMuted, inboxEnabled, pushEnabled, contentVisible, recipientViewingThread, quietHoursActive, paused, pushesLastHourInCategory, pushesToday, aggregationWindowOpen, cooldownActive, duplicateEvent); }
        public Facts withActorMuted(boolean v)         { return new Facts(type, self, blockedEitherWay, v, conversationMuted, inboxEnabled, pushEnabled, contentVisible, recipientViewingThread, quietHoursActive, paused, pushesLastHourInCategory, pushesToday, aggregationWindowOpen, cooldownActive, duplicateEvent); }
        public Facts withConversationMuted(boolean v)  { return new Facts(type, self, blockedEitherWay, actorMuted, v, inboxEnabled, pushEnabled, contentVisible, recipientViewingThread, quietHoursActive, paused, pushesLastHourInCategory, pushesToday, aggregationWindowOpen, cooldownActive, duplicateEvent); }
        public Facts withInbox(boolean v)              { return new Facts(type, self, blockedEitherWay, actorMuted, conversationMuted, v, pushEnabled, contentVisible, recipientViewingThread, quietHoursActive, paused, pushesLastHourInCategory, pushesToday, aggregationWindowOpen, cooldownActive, duplicateEvent); }
        public Facts withPush(boolean v)               { return new Facts(type, self, blockedEitherWay, actorMuted, conversationMuted, inboxEnabled, v, contentVisible, recipientViewingThread, quietHoursActive, paused, pushesLastHourInCategory, pushesToday, aggregationWindowOpen, cooldownActive, duplicateEvent); }
        public Facts withVisible(boolean v)            { return new Facts(type, self, blockedEitherWay, actorMuted, conversationMuted, inboxEnabled, pushEnabled, v, recipientViewingThread, quietHoursActive, paused, pushesLastHourInCategory, pushesToday, aggregationWindowOpen, cooldownActive, duplicateEvent); }
        public Facts withViewing(boolean v)            { return new Facts(type, self, blockedEitherWay, actorMuted, conversationMuted, inboxEnabled, pushEnabled, contentVisible, v, quietHoursActive, paused, pushesLastHourInCategory, pushesToday, aggregationWindowOpen, cooldownActive, duplicateEvent); }
        public Facts withQuiet(boolean v)              { return new Facts(type, self, blockedEitherWay, actorMuted, conversationMuted, inboxEnabled, pushEnabled, contentVisible, recipientViewingThread, v, paused, pushesLastHourInCategory, pushesToday, aggregationWindowOpen, cooldownActive, duplicateEvent); }
        public Facts withPaused(boolean v)             { return new Facts(type, self, blockedEitherWay, actorMuted, conversationMuted, inboxEnabled, pushEnabled, contentVisible, recipientViewingThread, quietHoursActive, v, pushesLastHourInCategory, pushesToday, aggregationWindowOpen, cooldownActive, duplicateEvent); }
        public Facts withCounts(int hour, int day)     { return new Facts(type, self, blockedEitherWay, actorMuted, conversationMuted, inboxEnabled, pushEnabled, contentVisible, recipientViewingThread, quietHoursActive, paused, hour, day, aggregationWindowOpen, cooldownActive, duplicateEvent); }
        public Facts withAggregation(boolean open, boolean cooldown) { return new Facts(type, self, blockedEitherWay, actorMuted, conversationMuted, inboxEnabled, pushEnabled, contentVisible, recipientViewingThread, quietHoursActive, paused, pushesLastHourInCategory, pushesToday, open, cooldown, duplicateEvent); }
        public Facts withDuplicate(boolean v)          { return new Facts(type, self, blockedEitherWay, actorMuted, conversationMuted, inboxEnabled, pushEnabled, contentVisible, recipientViewingThread, quietHoursActive, paused, pushesLastHourInCategory, pushesToday, aggregationWindowOpen, cooldownActive, v); }
    }

    /**
     * @param createInbox        write (or update) the inbox row
     * @param aggregateIntoOpen  fold into the open aggregation window instead of creating a new row
     * @param push               what to do about the push delivery
     * @param reason             the first rule that said "no" (OK when fully delivered)
     */
    public record Outcome(boolean createInbox, boolean aggregateIntoOpen, PushMode push, Reason reason) {
        static Outcome drop(Reason r) { return new Outcome(false, false, PushMode.NONE, r); }
    }

    public static Outcome decide(Facts f, Limits limits) {
        NotificationCatalogue t = f.type();
        boolean security = t.category().locked();                       // SECURITY ignores switches, pause and caps

        // 1–3: who and what — nothing at all is created.
        if (f.self())                 return Outcome.drop(Reason.SELF);
        if (f.blockedEitherWay())     return Outcome.drop(Reason.BLOCKED);
        if (f.actorMuted())           return Outcome.drop(Reason.ACTOR_MUTED);
        if (f.conversationMuted())    return Outcome.drop(Reason.CONVERSATION_MUTED);

        // 4: settings — inbox and push are separate switches (locked categories cannot be switched off).
        boolean inboxOn = security || f.inboxEnabled();
        boolean pushOn  = security || f.pushEnabled();
        if (!inboxOn)                 return Outcome.drop(Reason.INBOX_OFF);

        // 5: visibility/moderation: never notify about pending, rejected, deleted or private-to-others content.
        if (!f.contentVisible())      return Outcome.drop(Reason.NOT_VISIBLE);

        // 10 (evaluated before any side effect): a retried event never produces a second notification.
        if (f.duplicateEvent())       return Outcome.drop(Reason.DUPLICATE);

        // From here the inbox row exists; the rest only shapes the push.
        boolean aggregate = t.aggregable() && f.aggregationWindowOpen();
        PushMode push = PushMode.NOW;
        Reason reason = Reason.OK;

        if (!pushOn)                                               { push = PushMode.NONE; reason = Reason.PUSH_OFF; }
        else if (f.paused() && !security)                          { push = PushMode.NONE; reason = Reason.PAUSED; }
        else if (f.recipientViewingThread())                       { push = PushMode.NONE; reason = Reason.PRESENT_IN_THREAD; }
        else if (f.quietHoursActive() && !security) {
            if (t.priority() == NotificationCatalogue.Priority.P0) { push = PushMode.NOW_SILENT; reason = Reason.QUIET_HOURS; }
            else                                                   { push = PushMode.NONE;       reason = Reason.QUIET_HOURS; }
        }
        else if (!t.exemptFromCaps() && f.pushesLastHourInCategory() >= limits.perHourPerCategory())
                                                                   { push = PushMode.FOLDED; reason = Reason.RATE_LIMITED; }
        else if (!t.exemptFromCaps() && f.pushesToday() >= limits.dailyCapP1toP3())
                                                                   { push = PushMode.FOLDED; reason = Reason.DAILY_CAP; }
        else if (aggregate && f.cooldownActive() && !t.exemptFromCaps())
                                                                   { push = PushMode.NONE; reason = Reason.COOLDOWN; }

        return new Outcome(true, aggregate, push, reason);
    }
}
