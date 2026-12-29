package ak.dev.nibras.app.guest.web;

import ak.dev.nibras.app.guest.rules.GuestRules;

/** Where the sliding-window stamps live. The decision itself is {@code GuestRules.decideGuestBudget} (Redis: the same algorithm as one atomic script). */
public interface GuestBudgetStore {

    /**
     * @param ipKey  the per-IP counter key (always counted)
     * @param devKey the per-guest-id counter key, or null when there is no valid guest id (then the stricter IP limit applies)
     */
    Decision decide(GuestRules.BudgetKind kind, String ipKey, String devKey, long nowMs);

    record Decision(boolean allowed, long retryAfterMs) { }
}
