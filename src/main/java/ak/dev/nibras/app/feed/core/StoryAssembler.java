package ak.dev.nibras.app.feed.core;

import ak.dev.nibras.app.feed.config.FeedProperties;
import ak.dev.nibras.app.feed.core.SocialModels.Actor;
import ak.dev.nibras.app.feed.core.SocialModels.EligibleAction;
import ak.dev.nibras.app.feed.core.SocialModels.StoryDecision;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Story assembly (spec §3.6) as a pure function. The caller has already done the
 * privacy / block / mute / revocation filtering — what arrives here is the list of
 * actions the viewer is allowed to see. This class decides what the card says.
 *
 * <ol>
 *   <li>primary action by priority share &gt; comment &gt; reply &gt; reaction &gt; like,
 *       ties broken by relationship strength, then recency;</li>
 *   <li>up to {@code maxNamedActors} headline actors (highest strength) among the people
 *       who did the primary action, plus a count of the others;</li>
 *   <li>story type: {@code ORIGINAL} when the viewer follows the author (social context is
 *       still attached as a secondary line), otherwise the type of the primary action;</li>
 *   <li>social score per §3.7.</li>
 * </ol>
 */
public final class StoryAssembler {

    private StoryAssembler() { }

    /**
     * @return the decision, or {@code null} when there is no eligible friend activity
     */
    public static StoryDecision assemble(List<EligibleAction> actions,
                                         boolean viewerFollowsAuthor,
                                         boolean reel,
                                         ContentClass contentClass,
                                         Instant now,
                                         FeedProperties.Social p) {
        if (actions == null || actions.isEmpty()) return null;

        // Defensive: only tiers the configuration allows, and only inside window W.
        double windowH = FeedMath.windowHours(p, contentClass);
        List<EligibleAction> live = new ArrayList<>(actions.size());
        for (EligibleAction ea : actions) {
            if (ea == null || ea.actor() == null || ea.action() == null) continue;
            if (!ea.actor().tier().eligible(p)) continue;
            if (FeedMath.ageHours(ea.action().at(), now) > windowH) continue;
            live.add(ea);
        }
        if (live.isEmpty()) return null;

        // ── primary action ──
        Comparator<EligibleAction> byPriority = Comparator
                .comparingInt((EligibleAction e) -> e.action().type().priority())
                .thenComparingDouble(e -> e.actor().strength())
                .thenComparing(e -> e.action().at(), Comparator.nullsFirst(Comparator.naturalOrder()));
        EligibleAction top = live.stream().max(byPriority).orElseThrow();
        ActionType primary = top.action().type();

        // ── headline actors: distinct people who did the primary action ──
        Map<UUID, EligibleAction> bestByActor = new LinkedHashMap<>();
        live.stream()
                .filter(e -> e.action().type() == primary)
                .sorted(Comparator.comparingDouble((EligibleAction e) -> e.actor().strength()).reversed()
                        .thenComparing(e -> e.action().at(), Comparator.nullsLast(Comparator.reverseOrder())))
                .forEach(e -> bestByActor.putIfAbsent(e.actor().id(), e));
        List<EligibleAction> primaryActions = new ArrayList<>(bestByActor.values());
        List<Actor> headline = primaryActions.stream()
                .limit(Math.max(1, p.getMaxNamedActors()))
                .map(EligibleAction::actor)
                .toList();

        // ── social score: per actor, their strongest (weight × decay) action ──
        double h = FeedMath.socialHalfLifeHours(p, contentClass);
        Map<UUID, Double> perActor = new LinkedHashMap<>();
        Set<UUID> allActors = new LinkedHashSet<>();
        for (EligibleAction e : live) {
            allActors.add(e.actor().id());
            double term = e.actor().tier().weight(p)
                    * e.actor().strength()
                    * e.action().type().weight(p, e.action().hasCaption())
                    * FeedMath.halfLifeDecay(FeedMath.ageHours(e.action().at(), now), h);
            perActor.merge(e.actor().id(), term, Math::max);
        }
        double raw = perActor.values().stream().mapToDouble(Double::doubleValue).sum();
        double boost = FeedMath.socialBoost(raw, p.getTau());

        StoryType contextType = StoryType.forPrimary(primary, reel);
        StoryType type = viewerFollowsAuthor ? StoryType.ORIGINAL : contextType;

        List<String> reasons = new ArrayList<>(3);
        reasons.add(contextType.name());
        if (viewerFollowsAuthor) reasons.add("FOLLOWED_AUTHOR");
        if (top.actor().tier() == RelationshipTier.CLOSE_FRIEND) reasons.add("CLOSE_FRIEND");

        return new StoryDecision(type, primary, headline, primaryActions.size(),
                primaryActions, allActors, raw, boost, List.copyOf(reasons), viewerFollowsAuthor, List.copyOf(live));
    }
}
