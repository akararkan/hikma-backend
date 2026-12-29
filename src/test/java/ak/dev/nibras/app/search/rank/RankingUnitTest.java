package ak.dev.nibras.app.search.rank;

import ak.dev.nibras.app.search.SearchProperties;
import ak.dev.nibras.app.search.eval.RelevanceMetrics;
import ak.dev.nibras.app.search.index.SearchEngine.Candidate;
import ak.dev.nibras.app.search.text.QueryAnalyzer;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/** The ranking rules of spec §7, one assertion per rule. Pure — no database. */
class RankingUnitTest {

    static final Instant NOW = Instant.parse("2026-12-19T12:00:00Z");
    static final SearchProperties.Weights W = new SearchProperties.Weights();
    static final Ranker.Priors PRIORS = new Ranker.Priors(0.04, 0.008, 0.004, 0.006);

    static Candidate cand(UUID id, UUID author, String caption, String tags, double strict, double loose, double fuzzy, double spam, String reasons, Instant at) {
        return new Candidate("POST", id, author, "TEXT", "en", caption, tags, "", "", "", "", at, null, null, 0.6, spam, reasons, null, Map.of(), strict, loose, fuzzy, null, "STRICT_AND");
    }

    static Ranker.Context ctx(String q, Map<Long, Double> tags, Map<UUID, Map<Long, Integer>> pos, Ranker.Ablation ab) {
        return new Ranker.Context(QueryAnalyzer.analyze(q), W, NOW, tags, Map.of(), Map.of(), pos, Map.of(), Map.of(), Set.of(), Set.of(), Map.of(), false, false, PRIORS, ab);
    }

    static Ranker.Scored one(Candidate c, Ranker.Extra x, Ranker.Context ctx) { return Ranker.rank(List.of(c), Map.of(c.contentId(), x), ctx).get(0); }

    @Test void relevanceGateComesFirst_engagementCannotRescueAnIrrelevantItem() {
        UUID viral = UUID.randomUUID(), relevant = UUID.randomUUID();
        Candidate irrelevant = cand(viral, UUID.randomUUID(), "giveaway follow and win", "giveaway", 0, 0, 0.001, 0, null, NOW.minusSeconds(3600));
        Candidate good = cand(relevant, UUID.randomUUID(), "baking bread at home", "bread", 0.4, 0, 0, 0, null, NOW.minus(Duration.ofDays(30)));
        Map<UUID, Ranker.Extra> extras = Map.of(viral, new Ranker.Extra(new Ranker.Counters(1_000_000, 900_000, 400_000, 300_000, 300_000), null, 0, null, 0),
                relevant, new Ranker.Extra(new Ranker.Counters(50, 1, 0, 0, 0), null, 0, null, 0));
        List<Ranker.Scored> r = Ranker.rank(List.of(irrelevant, good), extras, ctx("bread", Map.of(), Map.of(), Ranker.Ablation.NONE));
        Ranker.Scored v = r.stream().filter(s -> s.id().equals(viral)).findFirst().orElseThrow();
        assertFalse(v.eligible(), "text relevance below the gate and no tag → not eligible, whatever the engagement");
        assertEquals(relevant, r.stream().filter(Ranker.Scored::eligible).findFirst().orElseThrow().id());
    }

    @Test void strictOutranksLoose() {
        Candidate strict = cand(UUID.randomUUID(), UUID.randomUUID(), "a", "", 0.5, 0, 0, 0, null, NOW);
        Candidate loose = cand(UUID.randomUUID(), UUID.randomUUID(), "a", "", 0, 0.5, 0, 0, null, NOW);
        Ranker.Context c = ctx("x", Map.of(), Map.of(), Ranker.Ablation.NONE);
        assertTrue(one(strict, new Ranker.Extra(Ranker.Counters.NONE, null, 0, null, 0), c).score() > one(loose, new Ranker.Extra(Ranker.Counters.NONE, null, 0, null, 0), c).score());
    }

    @Test void agreementMultiplierRisesWithSupportingLayers() {
        UUID one = UUID.randomUUID(), three = UUID.randomUUID();
        Candidate a = new Candidate("POST", one, UUID.randomUUID(), "TEXT", "en", "olive trees", "", "", "", "", "", NOW, null, null, 0.6, 0, null, null, Map.of(), 0.4, 0, 0, null, "S");
        Candidate b = new Candidate("POST", three, UUID.randomUUID(), "TEXT", "en", "olive trees", "olive", "olive harvest", "", "", "", NOW, null, null, 0.6, 0, null, null, Map.of(), 0.4, 0, 0, null, "S");
        Ranker.Context c = ctx("olive", Map.of(), Map.of(), Ranker.Ablation.NONE);
        Ranker.Scored sa = one(a, new Ranker.Extra(Ranker.Counters.NONE, null, 0, null, 0), c), sb = one(b, new Ranker.Extra(Ranker.Counters.NONE, null, 0, null, 0), c);
        assertEquals(W.getAgreementMin(), sa.agreement(), 1e-9);
        assertEquals(W.getAgreementMax(), sb.agreement(), 1e-9);
        assertTrue(sb.score() > sa.score());
        Ranker.Scored off = one(b, new Ranker.Extra(Ranker.Counters.NONE, null, 0, null, 0), ctx("olive", Map.of(), Map.of(), new Ranker.Ablation(false, false, true, false, false, false)));
        assertEquals(1.0, off.agreement(), 1e-9);
    }

    @Test void spamPenaltyIsBoundedAndReported() {
        UUID id = UUID.randomUUID();
        Candidate clean = cand(id, UUID.randomUUID(), "olive trees", "", 0.5, 0, 0, 0.0, null, NOW);
        Candidate stuffed = cand(UUID.randomUUID(), UUID.randomUUID(), "olive trees", "", 0.5, 0, 0, 1.0, "TAG_STUFFING", NOW);
        Ranker.Context c = ctx("olive", Map.of(), Map.of(), Ranker.Ablation.NONE);
        Ranker.Scored s = one(stuffed, new Ranker.Extra(Ranker.Counters.NONE, null, 0, null, 0), c);
        assertEquals(W.getSpamMaxPenalty(), s.spamPenalty(), 1e-9, "never more than the configured maximum");
        assertTrue(s.score() < one(clean, new Ranker.Extra(Ranker.Counters.NONE, null, 0, null, 0), c).score());
    }

    @Test void engagementIsEvidenceSmoothed_tinySamplesDoNotDominate() {
        // 1 view and 1 like is a 100 % like rate — but with no evidence it must stay near "typical" (0.5)
        double lucky = Ranker.engagement(new Ranker.Counters(1, 1, 1, 1, 1), PRIORS, W);
        double proven = Ranker.engagement(new Ranker.Counters(20_000, 2_400, 600, 400, 500), PRIORS, W);
        double none = Ranker.engagement(Ranker.Counters.NONE, PRIORS, W);
        assertEquals(0.5, none, 1e-9);
        assertTrue(lucky < proven, "lucky=" + lucky + " proven=" + proven);
        assertTrue(lucky < 0.75, "a one-view post must not look great: " + lucky);
    }

    @Test void rawPopularityDoesNotOutrankRelevanceAmongEligibleItems() {
        // same relevance, one has a million views but terrible rates: rates matter, not size
        UUID big = UUID.randomUUID(), small = UUID.randomUUID();
        Candidate a = cand(big, UUID.randomUUID(), "olive", "", 0.4, 0, 0, 0, null, NOW), b = cand(small, UUID.randomUUID(), "olive", "", 0.4, 0, 0, 0, null, NOW);
        Map<UUID, Ranker.Extra> ex = Map.of(big, new Ranker.Extra(new Ranker.Counters(1_000_000, 100, 10, 5, 5), null, 0, null, 0),
                small, new Ranker.Extra(new Ranker.Counters(1_000, 90, 30, 20, 25), null, 0, null, 0));
        List<Ranker.Scored> r = Ranker.rank(List.of(a, b), ex, ctx("olive", Map.of(), Map.of(), Ranker.Ablation.NONE));
        assertEquals(small, r.get(0).id());
    }

    @Test void freshnessHalfLifeDependsOnTimeSensitivity() {
        Candidate old = cand(UUID.randomUUID(), UUID.randomUUID(), "news", "", 0.4, 0, 0, 0, null, NOW.minus(Duration.ofDays(4)));
        Ranker.Extra x = new Ranker.Extra(Ranker.Counters.NONE, null, 0, null, 0);
        double evergreen = one(old, x, ctx("history", Map.of(), Map.of(), Ranker.Ablation.NONE)).parts().get("freshness");
        double breaking = one(old, x, ctx("breaking news", Map.of(), Map.of(), Ranker.Ablation.NONE)).parts().get("freshness");
        assertTrue(evergreen > 0.9);
        assertTrue(breaking < 0.3, "time-sensitive queries decay fast: " + breaking);
    }

    @Test void tagMatchUsesSlotWeightAndIgnoresUnfitTags() {
        UUID id = UUID.randomUUID();
        Map<Long, Double> q = Map.of(7L, 1.0);
        Candidate fit = cand(id, UUID.randomUUID(), "x", "", 0, 0, 0, 0, null, NOW);
        double slot1 = one(fit, new Ranker.Extra(Ranker.Counters.NONE, null, 0, null, 0), ctx("#olive", q, Map.of(id, Map.of(7L, 1)), Ranker.Ablation.NONE)).parts().get("tag");
        double slot7 = one(fit, new Ranker.Extra(Ranker.Counters.NONE, null, 0, null, 0), ctx("#olive", q, Map.of(id, Map.of(7L, 7)), Ranker.Ablation.NONE)).parts().get("tag");
        double slot12 = one(fit, new Ranker.Extra(Ranker.Counters.NONE, null, 0, null, 0), ctx("#olive", q, Map.of(id, Map.of(7L, 12)), Ranker.Ablation.NONE)).parts().get("tag");
        assertTrue(slot1 > slot7 && slot7 > 0 && slot12 == 0);
        // the tag is on the item's unfit list → earns nothing
        Candidate unfit = cand(id, UUID.randomUUID(), "x", "", 0, 0, 0, 0.3, "TAG_TEXT_MISMATCH;unfit=olive", NOW);
        Ranker.Context c = new Ranker.Context(QueryAnalyzer.analyze("#olive"), W, NOW, q, Map.of(), Map.of(7L, "olive"), Map.of(id, Map.of(7L, 1)), Map.of(), Map.of(), Set.of(), Set.of(), Map.of(), false, false, PRIORS, Ranker.Ablation.NONE);
        assertEquals(0.0, one(unfit, new Ranker.Extra(Ranker.Counters.NONE, null, 0, null, 0), c).parts().get("tag"));
    }

    @Test void personalizationIsCappedAndSwitchesOff() {
        UUID id = UUID.randomUUID();
        Candidate c0 = new Candidate("POST", id, UUID.randomUUID(), "TEXT", "ckb", "x", "", "", "", "", "", NOW, null, null, 0.6, 0, null, null, Map.of(), 0.4, 0, 0, null, "S");
        Ranker.Context on = new Ranker.Context(QueryAnalyzer.analyze("x"), W, NOW, Map.of(), Map.of(), Map.of(), Map.of(id, Map.of(5L, 1)), Map.of(), Map.of(), Set.of(5L), Set.of("ckb"), Map.of(3, 1.0), true, false, PRIORS, Ranker.Ablation.NONE);
        Ranker.Scored s = one(c0, new Ranker.Extra(Ranker.Counters.NONE, 3, 0, null, 0), on);
        assertTrue(s.parts().get("personal") <= 1.0 + 1e-9);
        Ranker.Context off = new Ranker.Context(QueryAnalyzer.analyze("x"), W, NOW, Map.of(), Map.of(), Map.of(), Map.of(id, Map.of(5L, 1)), Map.of(), Map.of(), Set.of(5L), Set.of("ckb"), Map.of(3, 1.0), false, false, PRIORS, Ranker.Ablation.NONE);
        assertEquals(0.0, one(c0, new Ranker.Extra(Ranker.Counters.NONE, 3, 0, null, 0), off).parts().get("personal"));
        // total effect bounded by wPers
        assertTrue(s.score() - one(c0, new Ranker.Extra(Ranker.Counters.NONE, 3, 0, null, 0), off).score() <= W.getWPers() * 1.2 + 1e-9);
    }

    @Test void testPoolIsBoundedByAgeSpamAndImpressions() {
        UUID id = UUID.randomUUID();
        Candidate fresh = cand(id, UUID.randomUUID(), "olive", "", 0.4, 0, 0, 0, null, NOW.minus(Duration.ofHours(5)));
        Ranker.Extra x = new Ranker.Extra(Ranker.Counters.NONE, null, 0, null, 0);
        assertTrue(one(fresh, x, ctx("olive", Map.of(), Map.of(), Ranker.Ablation.NONE)).testPool());
        Candidate old = cand(UUID.randomUUID(), UUID.randomUUID(), "olive", "", 0.4, 0, 0, 0, null, NOW.minus(Duration.ofDays(30)));
        assertFalse(one(old, x, ctx("olive", Map.of(), Map.of(), Ranker.Ablation.NONE)).testPool());
        Candidate spammy = cand(UUID.randomUUID(), UUID.randomUUID(), "olive", "", 0.4, 0, 0, 0.6, "COPIED_CAPTION", NOW.minus(Duration.ofHours(5)));
        assertFalse(one(spammy, x, ctx("olive", Map.of(), Map.of(), Ranker.Ablation.NONE)).testPool());
        Ranker.Context seen = new Ranker.Context(QueryAnalyzer.analyze("olive"), W, NOW, Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), Map.of(id, new Ranker.SearchStats(80, 0)), Set.of(), Set.of(), Map.of(), false, false, PRIORS, Ranker.Ablation.NONE);
        assertFalse(one(fresh, x, seen).testPool(), "already got its stage-1 impressions without earning clicks");
    }

    // ── diversity ──

    record D(UUID id, UUID author, String dupKey, double score, boolean testPool) implements Diversifier.Item {
        public UUID id() { return id; } public UUID author() { return author; } public String dupKey() { return dupKey; } public double score() { return score; } public boolean testPool() { return testPool; }
    }

    @Test void diversityCapsCreatorsPerPageAndRemovesNearDuplicates() {
        UUID a = UUID.randomUUID(), b = UUID.randomUUID(), c = UUID.randomUUID(), d = UUID.randomUUID();
        List<D> in = new ArrayList<>();
        for (UUID author : List.of(a, b, c, d)) for (int i = 0; i < 3; i++) in.add(new D(UUID.randomUUID(), author, null, 1.0 - in.size() * 0.01, false));
        List<D> out = Diversifier.compose(in, 6, 2, 0, true);
        assertEquals(12, out.size(), "nothing is lost");
        Map<UUID, Long> first = new HashMap<>();
        out.subList(0, 6).forEach(x -> first.merge(x.author(), 1L, Long::sum));
        first.values().forEach(n -> assertTrue(n <= 2, "at most two per creator on the first page: " + first));
        assertEquals(3, first.size());

        List<D> dup = List.of(new D(UUID.randomUUID(), a, "k1", 0.9, false), new D(UUID.randomUUID(), b, "k1", 0.8, false), new D(UUID.randomUUID(), b, null, 0.7, false));
        assertEquals(2, Diversifier.compose(dup, 5, 2, 0, true).size(), "copied caption is shown once");
    }

    @Test void testPoolNeverTakesFirstPositionAndIsBoundedPerPage() {
        List<D> in = new ArrayList<>();
        for (int i = 0; i < 20; i++) in.add(new D(UUID.randomUUID(), UUID.randomUUID(), null, 1.0 - i * 0.01, false));
        for (int i = 0; i < 10; i++) in.add(new D(UUID.randomUUID(), UUID.randomUUID(), null, 2.0 + i, true));   // pool items even score highest
        List<D> out = Diversifier.compose(in, 10, 2, 0.12, true);
        assertFalse(out.get(0).testPool(), "a test-pool item never takes position 1");
        long poolInFirstPage = out.subList(0, 10).stream().filter(D::testPool).count();
        assertTrue(poolInFirstPage <= 1, "12 % of 10 slots = 1: " + poolInFirstPage);
        assertEquals(30, out.size());
    }

    // ── metrics ──

    @Test void relevanceMetricsAgainstHandComputedValues() {
        UUID a = UUID.randomUUID(), b = UUID.randomUUID(), c = UUID.randomUUID(), d = UUID.randomUUID();
        Map<UUID, Integer> judged = Map.of(a, 3, b, 2, c, 1);
        assertEquals(1.0, RelevanceMetrics.ndcg(List.of(a, b, c), judged, 10), 1e-9);
        assertTrue(RelevanceMetrics.ndcg(List.of(d, c, b, a), judged, 10) < 1.0);
        assertEquals(0.5, RelevanceMetrics.mrr(List.of(d, a), judged, 2), 1e-9);
        assertEquals(1.0, RelevanceMetrics.recall(List.of(a, b, d), judged, 50, 2), 1e-9);
        assertEquals(0.4, RelevanceMetrics.precision(List.of(a, b, d), judged, 5, 2), 1e-9);
        assertEquals(0.0, RelevanceMetrics.ndcg(List.of(a), Map.of(), 10));
    }

    @Test void highlighterMarksStrictAndLooseMatchesInMixedScriptText() {
        List<Highlighter.Range> r = Highlighter.ranges("Çiya û ڕێکەوت Nibras", Set.of("nibras"), Set.of("ciya", "ریکهوت"));
        assertEquals(3, r.size());
        assertEquals(new Highlighter.Range(0, 4, true), r.get(0));
        assertTrue(r.get(1).loose());
        assertFalse(r.get(2).loose());
        assertEquals("Nibras", "Çiya û ڕێکەوت Nibras".substring(r.get(2).start(), r.get(2).end()));
        assertTrue(Highlighter.ranges(null, Set.of("a"), Set.of()).isEmpty());
    }
}
