package ak.dev.nibras.app.moderation.text.job;

import ak.dev.nibras.app.moderation.text.store.DecisionStore;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * Undoes what a decision did to its item when a person overturns it (a review or an appeal): clears a LIMIT flag, or restores an item a LATE hold
 * (no moderation case) hid. A hold that has a case is published by the case applier instead, so it is left alone here. Never throws.
 */
@Slf4j
@Component
public class TextItemRelease {

    private final ObjectProvider<RescanEffect> effects;
    private final DecisionStore decisions;

    public TextItemRelease(ObjectProvider<RescanEffect> effects, DecisionStore decisions) {
        this.effects = effects;
        this.decisions = decisions;
    }

    /** @return true when some effect took it */
    public boolean release(DecisionStore.Row d) {
        if (d == null || d.entityType() == null || d.entityRef() == null) return false;
        boolean limit = d.action().equals("limit");
        boolean lateHold = (d.action().equals("hold") || d.action().equals("block") || d.action().equals("escalate")) && d.caseId() == null;
        if (!limit && !lateHold) return false;
        try {
            // a newer decision about the same item (an edit, a later rescan) supersedes this one: its state is not ours to undo
            var latest = decisions.latestForEntity(d.entityType(), d.entityRef());
            if (latest.isPresent() && !latest.get().id().equals(d.id())) return false;
            // a blocked edit never changed the item; only a decision the rescan lane raised on an existing item set a state that can be lifted
            if (lateHold && !decisions.raised(d.id())) return false;
        } catch (RuntimeException ex) {
            log.warn("[MODTEXT] a release could not be checked ({}); nothing is released", ex.getClass().getSimpleName());
            return false;
        }
        boolean any = false;
        List<RescanEffect> list = effects.orderedStream().toList();
        for (RescanEffect e : list) {
            if (!e.supports(d.entityType())) continue;
            try {
                e.release(d.entityType(), d.entityRef(), d.action());
                any = true;
            } catch (RuntimeException ex) {
                log.error("[MODTEXT] an overturned decision could not be released ({})", ex.getClass().getSimpleName());
            }
        }
        return any;
    }
}
