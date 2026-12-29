package ak.dev.nibras.app.moderation.text.service;

import java.util.Set;

/**
 * What the signed-in admin may do in the reviewer tools (BRIEF 6.5, from the allow-lists of {@code TextModRoles}): {@code langs} the languages whose
 * reviews and appeals they may read ({@code null} = every language), {@code review} resolve reviews and appeals, {@code childSafety} the priority-1
 * items, {@code lead} the word list, the settings and stop-everything.
 */
public record TextAccess(Set<String> langs, boolean review, boolean lead, boolean childSafety) {

    public boolean sees(String lang) {
        return langs == null || langs.contains(lang);
    }

    /** May this person open an item of this priority and language? Priority 1 only for child-safety reviewers; the others need the review ability. */
    public boolean canOpen(int priority, String lang) {
        if (priority == 1) return childSafety && sees(lang);
        return review && sees(lang);
    }

    public Set<Integer> priorities() {
        if (review && childSafety) return Set.of(1, 2, 3);
        if (review) return Set.of(2, 3);
        if (childSafety) return Set.of(1);
        return Set.of();
    }
}
