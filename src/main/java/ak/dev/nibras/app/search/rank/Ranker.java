package ak.dev.nibras.app.search.rank;

import ak.dev.nibras.app.search.SearchProperties;
import ak.dev.nibras.app.search.index.SearchEngine.Candidate;
import ak.dev.nibras.app.search.text.QueryAnalyzer;
import ak.dev.nibras.app.search.text.TagExtractor;
import ak.dev.nibras.app.search.text.TextNormalizer;

import java.time.Duration;
import java.time.Instant;
import java.util.*;

/**
 * Scores retrieved candidates (spec §7.2). The relevance gate comes FIRST: an item is eligible only if its text relevance,
 * tag match or semantic similarity clears a threshold — engagement, freshness and personalization only order items that are
 * already relevant, and can never rescue an irrelevant one.
 *
 * <pre>
 *   eligible = TextRel ≥ minText  OR  TagMatch ≥ minTag  OR  Semantic ≥ minSem
 *   Score    = wText·TextRel + wTag·TagMatch + wSem·Semantic            // relevance
 *            + wEng·Engagement + wQual·Quality                           // quality
 *            + wFresh·Freshness + wSoc·Social + wPers·Personal          // context
 *   Score   *= AgreementMultiplier · (1 − SpamPenalty)
 * </pre>
 * Pure: every input is passed in, so every component is unit-testable and ablations are a flag away.
 */
public final class Ranker {

    private Ranker() { }

    /** Raw engagement counters for one item (from the feed's counters). */
    public record Counters(long views, long likes, long comments, long shares, long saves) {
        public static final Counters NONE = new Counters(0, 0, 0, 0, 0);
    }

    /** Smoothing priors per view (the feed's own priors, reused). */
    public record Priors(double like, double comment, double share, double save) { }

    /** Which components an ablation switches off. */
    public record Ablation(boolean noLoose, boolean noAlias, boolean noAgreement, boolean noEngagement, boolean noPersonalization,
                           boolean noFeedback) {
        public static final Ablation NONE = new Ablation(false, false, false, false, false, false);
    }

    /** Everything about the query and viewer the scoring needs. */
    public record Context(QueryAnalyzer.Analysis query, SearchProperties.Weights w, Instant now,
                          Map<Long, Double> queryTags,                 // tagId → match kind weight (1 exact, .9 alias, .75 loose, .5 prefix)
                          Map<Long, Double> tagSpecificity,            // tagId → 0..1 (IDF-based)
                          Map<Long, String> tagKeys,                   // tagId → canonical key (to apply the per-item 'unfit tag' list)
                          Map<UUID, Map<Long, Integer>> tagPositions,  // item → (tagId → 1-based slot)
                          Map<UUID, Double> feedbackBonus,             // item → 0..1 position-bias-corrected search CTR evidence
                          Map<UUID, SearchStats> searchStats,          // item → impressions / clicks in search (test pool)
                          Set<Long> followedTags, Set<String> languages, Map<Integer, Double> interests,
                          boolean personalize, boolean headQuery, Priors priors, Ablation ablation) { }

    public record SearchStats(long impressions, long clicks) { }

    /** Per-item inputs that are not part of the index. */
    public record Extra(Counters counters, Integer topicId, double social, String socialLabel, int socialCount) { }

    public record Scored(Candidate c, double score, boolean eligible, Map<String, Double> parts, List<String> matchedOn,
                         double agreement, double spamPenalty, boolean testPool, Set<String> unfitTags, Extra extra)
            implements Diversifier.Item {
        @Override public UUID id() { return c.contentId(); }
        @Override public UUID author() { return c.authorId(); }
        @Override public String dupKey() { return c.dupKey(); }
        @Override public boolean testPool() { return testPool; }
    }

    public static List<Scored> rank(List<Candidate> candidates, Map<UUID, Extra> extras, Context ctx) {
        List<Scored> out = new ArrayList<>(candidates.size());
        for (Candidate c : candidates) out.add(score(c, extras.getOrDefault(c.contentId(), new Extra(Counters.NONE, null, 0, null, 0)), ctx));
        out.sort(Comparator.comparingDouble(Scored::score).reversed().thenComparing(s -> s.c().publishedAt(), Comparator.reverseOrder()));
        return out;
    }

    static Scored score(Candidate c, Extra x, Context ctx) {
        SearchProperties.Weights w = ctx.w();
        Ablation ab = ctx.ablation();
        Map<String, Double> parts = new LinkedHashMap<>();

        // ── text relevance: strict outranks loose, fuzzy below that ──
        double text = Math.max(c.strictRank(), Math.max(ab.noLoose() ? 0 : c.looseRank() * w.getLooseFactor(), c.fuzzyRank() * w.getFuzzyFactor()));
        text = clamp01(text);

        // ── tag match: kind weight × slot weight × specificity; tags the spam scorer found unfit are ignored ──
        Set<String> unfit = unfitOf(c.spamReasons());
        double tag = 0;
        Map<Long, Integer> positions = ctx.tagPositions().getOrDefault(c.contentId(), Map.of());
        for (Map.Entry<Long, Integer> e : positions.entrySet()) {
            Double kind = ctx.queryTags().get(e.getKey());
            if (kind == null) continue;
            if (unfit.contains(ctx.tagKeys().getOrDefault(e.getKey(), ""))) continue;      // a tag that does not fit the content earns nothing
            if (ab.noAlias() && kind < 1.0 && kind >= 0.85) continue;           // alias-resolved matches off in the ablation
            double slot = TagExtractor.slotWeight(e.getValue());
            if (slot <= 0) continue;
            double spec = ctx.tagSpecificity().getOrDefault(e.getKey(), 0.5);
            tag = Math.max(tag, kind * slot * (0.5 + 0.5 * spec));
        }
        tag = clamp01(tag);

        double sem = 0;      // the semantic layer is a documented stub (no vector index in this database)
        boolean eligible = text >= w.getMinText() || tag >= w.getMinTag() || sem >= w.getMinSem();

        // ── layers that support the query (agreement) and matchedOn ──
        Set<String> qs = new HashSet<>(ctx.query().strictTokens()), ql = new HashSet<>(ctx.query().stemTokens());
        ql.addAll(ctx.query().looseTokens());
        for (String t : ctx.query().tagOperands()) { qs.addAll(Arrays.asList(t.split("_"))); }
        List<String> matched = new ArrayList<>();
        String lg = ctx.query().language();
        if (layerMatches(c.caption(), qs, ql, lg)) matched.add("caption");
        if (tag > 0 || layerMatches(c.tagsText(), qs, ql, lg)) matched.add("tags");
        if (layerMatches(c.ocr(), qs, ql, lg)) matched.add("ocr");
        if (layerMatches(c.asr(), qs, ql, lg)) matched.add("speech");
        if (layerMatches(c.alt(), qs, ql, lg)) matched.add("alt");
        if (layerMatches(c.place(), qs, ql, lg)) matched.add("place");
        int agreeing = (int) matched.stream().filter(m -> m.equals("caption") || m.equals("tags") || m.equals("ocr") || m.equals("speech")).count();
        double agreement = ab.noAgreement() || agreeing == 0 ? 1.0
                : w.getAgreementMin() + (w.getAgreementMax() - w.getAgreementMin()) * Math.min(2, agreeing - 1) / 2.0;

        // ── engagement: rates per view, smoothed with a prior, mapped to (0,1) around "typical" = 0.5 ──
        double eng = ab.noEngagement() ? 0.5 : engagement(x.counters(), ctx.priors(), w);
        double qual = c.quality();
        if (ctx.query().language() != null && ctx.query().language().equals(c.language())) qual = Math.min(1, qual + 0.10);

        // ── freshness ──
        double halfLifeDays = ctx.query().timeSensitive() ? w.getHalfLifeTimeSensitiveDays() : w.getHalfLifeEvergreenDays();
        double ageDays = Math.max(0, Duration.between(c.publishedAt(), ctx.now()).toMinutes() / 1440.0);
        double fresh = Math.pow(0.5, ageDays / halfLifeDays);

        // ── social proof (a small boost + a label; privacy was applied upstream) ──
        double soc = clamp01(x.social());

        // ── light personalization, total effect capped ──
        double pers = 0;
        if (ctx.personalize() && !ab.noPersonalization()) {
            double lang = c.language() != null && ctx.languages().contains(c.language()) ? 1 : 0;
            double ft = 0;
            for (Long id : positions.keySet()) if (ctx.followedTags().contains(id)) { ft = 1; break; }
            double in = x.topicId() == null ? 0 : clamp01(ctx.interests().getOrDefault(x.topicId(), 0.0));
            pers = Math.min(w.getPersCap(), w.getPersLanguage() * lang * w.getPersCap() + w.getPersFollowedTag() * ft * w.getPersCap() + w.getPersInterest() * in * w.getPersCap());
            pers = pers / Math.max(1e-9, w.getPersCap());          // back to 0..1 so wPers bounds the total effect
        }

        double fb = ab.noFeedback() ? 0 : Math.min(w.getFeedbackMaxBonus(), ctx.feedbackBonus().getOrDefault(c.contentId(), 0.0) * w.getFeedbackMaxBonus());

        double wText = w.getWText() + w.getWSem();                   // semantic off → its weight goes back to text
        double relevance = wText * text + w.getWTag() * tag + 0 * sem;
        double quality = w.getWEng() * eng + w.getWQual() * qual + w.getWEng() * fb;
        double context = w.getWFresh() * fresh + w.getWSoc() * soc + w.getWPers() * pers;
        double penalty = Math.min(w.getSpamMaxPenalty(), c.spam() * w.getSpamMaxPenalty());
        double score = (relevance + quality + context) * agreement * (1 - penalty);

        parts.put("text", round(text)); parts.put("tag", round(tag)); parts.put("engagement", round(eng)); parts.put("quality", round(qual));
        parts.put("freshness", round(fresh)); parts.put("social", round(soc)); parts.put("personal", round(pers)); parts.put("feedback", round(fb));

        boolean pool = eligible && isTestPoolCandidate(c, ctx);
        return new Scored(c, round(score), eligible, parts, matched, round(agreement), round(penalty), pool, unfit, x);
    }

    static double engagement(Counters k, Priors p, SearchProperties.Weights w) {
        double v = Math.max(0, k.views());
        double like = rate(k.likes(), v, p.like(), w), comment = rate(k.comments(), v, p.comment(), w),
                share = rate(k.shares(), v, p.share(), w), save = rate(k.saves(), v, p.save(), w);
        return 0.30 * like + 0.25 * comment + 0.25 * share + 0.20 * save;
    }

    /** Evidence-smoothed rate → sigmoid of its log ratio to the prior: exactly typical = 0.5; no views = 0.5. */
    private static double rate(double events, double views, double prior, SearchProperties.Weights w) {
        double alpha = w.getEngAlpha();
        double smoothed = (Math.max(0, events) + alpha * prior) / (views + alpha);
        double ratio = smoothed / Math.max(1e-9, prior);
        return 1.0 / (1.0 + Math.exp(-Math.log(ratio)));
    }

    /** New and thinly-tested: gets a bounded chance (spec §7.5). Staged by impressions and early click-through. */
    static boolean isTestPoolCandidate(Candidate c, Context ctx) {
        SearchProperties.Weights w = ctx.w();
        long ageH = Duration.between(c.publishedAt(), ctx.now()).toHours();
        if (ageH > w.getTestPoolMaxAgeHours() || c.spam() > 0.3) return false;
        SearchStats st = ctx.searchStats().getOrDefault(c.contentId(), new SearchStats(0, 0));
        double ctr = st.impressions() == 0 ? 0 : (double) st.clicks() / st.impressions();
        long cap = ctr >= w.getTestPoolBaselineCtr() && st.impressions() >= w.getTestPoolStage1Impressions() ? w.getTestPoolStage2Impressions() : w.getTestPoolStage1Impressions();
        return st.impressions() < cap;
    }

    private static boolean layerMatches(String text, Set<String> strict, Set<String> loose, String lang) {
        if (text == null || text.isBlank()) return false;
        for (String t : TextNormalizer.strictTokens(text)) {
            if (strict.contains(t) || loose.contains(TextNormalizer.looseOfStrict(t)) || loose.contains(TextNormalizer.looseStemOfStrict(t, lang))) return true;
        }
        return false;
    }

    static Set<String> unfitOf(String reasons) {
        if (reasons == null) return Set.of();
        int i = reasons.indexOf(";unfit=");
        if (i < 0) return Set.of();
        return new HashSet<>(Arrays.asList(reasons.substring(i + 7).split("\\|")));
    }

    private static double clamp01(double v) { return v < 0 ? 0 : (v > 1 ? 1 : v); }
    private static double round(double v) { return Math.round(v * 10000.0) / 10000.0; }
}
