package ak.dev.nibras.app.moderation.text.job;

import ak.dev.nibras.app.moderation.text.rules.TextMod;
import ak.dev.nibras.app.moderation.text.service.TextModMetrics;
import ak.dev.nibras.app.moderation.text.service.TextModerationService;
import ak.dev.nibras.app.moderation.text.store.DecisionStore;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * The rescan lane (BRIEF 7.7): load the CURRENT text of the item, decide again, and RAISE the action when the new answer is higher. It NEVER lowers
 * an action by itself. A decision that asked for a rescan only because the model was missing is closed once a complete score is in; if no source
 * can read that kind of item yet, nothing happens and the decision stays open (the nightly sweep looks at the last day only).
 */
@Slf4j
@Service
public class TextRescanService {

    public enum Outcome { CLOSED, RAISED, NO_SOURCE, NOT_NEEDED, GONE, UNCHANGED }

    private final DecisionStore decisions;
    private final TextModerationService service;
    private final List<RescanSource> sources;
    private final List<RescanEffect> effects;
    private final TextModMetrics metrics;

    @org.springframework.beans.factory.annotation.Autowired
    public TextRescanService(DecisionStore decisions, TextModerationService service, ObjectProvider<RescanSource> sources, ObjectProvider<RescanEffect> effects,
                             TextModMetrics metrics) {
        this(decisions, service, sources.orderedStream().toList(), effects.orderedStream().toList(), metrics);
    }

    public TextRescanService(DecisionStore decisions, TextModerationService service, List<RescanSource> sources, List<RescanEffect> effects, TextModMetrics metrics) {
        this.decisions = decisions;
        this.service = service;
        this.sources = sources;
        this.effects = effects;
        this.metrics = metrics;
    }

    public Outcome rescan(UUID decisionId) {
        DecisionStore.Row old = decisions.find(decisionId).orElse(null);
        if (old == null || old.entityType() == null) return Outcome.GONE;
        if (!old.rescan()) return Outcome.NOT_NEEDED;                                            // idempotent: already done
        RescanSource source = sources.stream().filter(s -> s.supports(old.entityType())).findFirst().orElse(null);
        if (source == null) {
            metrics.count("rescan.no_source");
            return Outcome.NO_SOURCE;
        }
        Optional<RescanSource.Item> item = source.load(old.entityType(), old.entityRef());
        if (item.isEmpty()) {
            decisions.clearRescan(decisionId);                                                   // the item is gone: nothing left to check
            return Outcome.GONE;
        }
        Optional<TextModerationService.Recheck> again = service.recheck(item.get().submission(), item.get().reply());
        if (again.isEmpty()) return Outcome.UNCHANGED;
        TextModerationService.Recheck r = again.get();
        metrics.count("rescan.done");
        int oldRank = TextMod.ACTIONS.indexOf(old.action());
        if (r.rank() > oldRank) {
            TextModerationService.Verdict v = service.commitRecheck(r, old.userId(), old.entityType(), old.entityRef());
            decisions.clearRescan(decisionId);
            for (RescanEffect e : effects) {
                if (!e.supports(old.entityType())) continue;
                try {
                    e.raise(old.entityType(), old.entityRef(), v);
                } catch (RuntimeException ex) {
                    metrics.count("rescan.effect_failed");
                    log.error("[MODTEXT] a raised decision could not be applied ({})", ex.getClass().getSimpleName());
                }
            }
            metrics.count("rescan.raised");
            return Outcome.RAISED;
        }
        if (r.complete()) {                                                 // a complete answer and nothing higher: close it, keep the action
            decisions.clearRescan(decisionId);
            return Outcome.CLOSED;
        }
        return Outcome.UNCHANGED;
    }
}
