package ak.dev.nibras.app.search.api;

import ak.dev.nibras.app.feed.config.FeedProperties;
import ak.dev.nibras.app.feed.core.SocialModels.StoryDecision;
import ak.dev.nibras.app.feed.core.ContentClass;
import ak.dev.nibras.app.feed.social.EligibilityService;
import ak.dev.nibras.app.feed.social.RelationshipService;
import ak.dev.nibras.app.feed.social.SocialContextService;
import ak.dev.nibras.app.feed.store.ProfileLookup;
import ak.dev.nibras.app.feed.store.TopicScoreStore;
import ak.dev.nibras.app.post.cassandra.entity.PostByIdEntity;
import ak.dev.nibras.app.post.cassandra.entity.PostCounterEntity;
import ak.dev.nibras.app.post.cassandra.repository.PostCounterRepository;
import ak.dev.nibras.app.post.cassandra.service.PostHydrator;
import ak.dev.nibras.app.post.dto.FeedItemResponse;
import ak.dev.nibras.app.search.SearchProperties;
import ak.dev.nibras.app.search.api.SearchDtos.*;
import ak.dev.nibras.app.search.index.SearchEngine;
import ak.dev.nibras.app.search.index.SearchEngine.Candidate;
import ak.dev.nibras.app.search.index.SearchEngine.EngineQuery;
import ak.dev.nibras.app.search.index.SearchEngine.Stage;
import ak.dev.nibras.app.search.rank.Diversifier;
import ak.dev.nibras.app.search.rank.Highlighter;
import ak.dev.nibras.app.search.rank.Ranker;
import ak.dev.nibras.app.search.tag.TagService;
import ak.dev.nibras.app.search.text.QueryAnalyzer;
import ak.dev.nibras.app.search.text.QueryAnalyzer.Analysis;
import ak.dev.nibras.app.search.text.QueryAnalyzer.Intent;
import ak.dev.nibras.app.search.text.TagExtractor;
import ak.dev.nibras.app.search.text.TextNormalizer;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.stream.Collectors;

/**
 * The search pipeline (spec §3):
 * query understanding → retrieval → pre-rank → AUTHORITATIVE visibility gate → ranking → composition → snapshot → page.
 *
 * <p>Graceful degradation (rule 6, §14): each optional stage is wrapped; on failure it is dropped and reported in
 * {@code meta.degradedStages}, in this order — semantic (stub), fuzzy expansion, social proof, personalization — always keeping
 * lexical + tag retrieval and the visibility gate. If the gate itself fails the answer is EMPTY, never unchecked content.</p>
 */
@Slf4j
@Service
public class SearchService {

    public enum TypeFilter { ALL, REELS, POSTS, PHOTOS, PEOPLE, TAGS }

    private static final int PRESELECT = 150;

    private final SearchProperties props;
    private final SearchEngine engine;
    private final TagService tags;
    private final VisibilityGate gate;
    private final PostCounterRepository counters;
    private final PostHydrator hydrator;
    private final ProfileLookup profiles;
    private final EligibilityService eligibility;
    private final RelationshipService relationships;
    private final SocialContextService social;
    private final TopicScoreStore topics;
    private final FeedProperties feedProps;
    private final SnapshotStore snapshots;
    private final QueryLogService logs;
    private final PeopleSearch people;
    private final FeedbackService feedback;
    private final SensitiveGuard sensitive;
    private final SuggestionService suggestions;
    private final TrendingService trending;
    private final NamedParameterJdbcTemplate jdbc;
    private final MeterRegistry meters;
    /** Text moderation v2: a LIMITED query is searched as usual but never stored and gets no suggestions. Optional; absent = nothing changes. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private ak.dev.nibras.app.moderation.text.service.TextSearchGate textGate;

    public SearchService(SearchProperties props, SearchEngine engine, TagService tags, VisibilityGate gate, PostCounterRepository counters,
                         PostHydrator hydrator, ProfileLookup profiles, EligibilityService eligibility, RelationshipService relationships,
                         SocialContextService social, TopicScoreStore topics, FeedProperties feedProps, SnapshotStore snapshots,
                         QueryLogService logs, PeopleSearch people, FeedbackService feedback, SensitiveGuard sensitive,
                         SuggestionService suggestions, TrendingService trending, NamedParameterJdbcTemplate jdbc, MeterRegistry meters) {
        this.props = props; this.engine = engine; this.tags = tags; this.gate = gate; this.counters = counters; this.hydrator = hydrator;
        this.profiles = profiles; this.eligibility = eligibility; this.relationships = relationships; this.social = social; this.topics = topics;
        this.feedProps = feedProps; this.snapshots = snapshots; this.logs = logs; this.people = people; this.feedback = feedback;
        this.sensitive = sensitive; this.suggestions = suggestions; this.trending = trending; this.jdbc = jdbc; this.meters = meters;
    }

    public record Request(String q, String type, String time, String language, String sort, String cursor, Integer limit, boolean explain,
                          Ranker.Ablation ablation) {
        public Request(String q, String type, String time, String language, String sort, String cursor, Integer limit, boolean explain) {
            this(q, type, time, language, sort, cursor, limit, explain, Ranker.Ablation.NONE);
        }
    }

    /** Output of the compute stage, before paging. */
    record Computed(List<Ranker.Scored> ordered, String normalized, String correctedFrom, Intent intent, TagService.TagRow primaryTag,
                    List<TagService.TagRow> matchedTags, List<PeopleSearch.Hit> peopleHits, Map<UUID, Ranker.Scored> byId) { }

    // ════════════════════════════════════════════════════════════════════════════
    public SearchResponse search(UUID viewer, Request req) {
        if (!props.isEnabled()) throw SearchMessages.disabled();
        long t0 = System.nanoTime();
        Analysis a = QueryAnalyzer.analyze(req.q());
        if (a.empty()) throw SearchMessages.bad(SearchMessages.QUERY_EMPTY, "Type something to search for.");
        TypeFilter tf = parseType(req.type());
        int limit = Math.max(1, Math.min(req.limit() == null ? props.getLimits().getDefaultPageSize() : req.limit(), props.getLimits().getMaxPageSize()));
        QueryLogService.Settings st = viewer == null ? new QueryLogService.Settings(false, false, false) : logs.settingsOf(viewer);
        boolean limitedQuery = textGate != null && textGate.limited(viewer, req.q());
        List<String> degraded = new ArrayList<>();
        Optional<String> support = sensitive.supportKeyFor(a);
        SupportCard card = support.map(k -> sensitive.wordingFor(k, a.language())
                .map(w -> new SupportCard(k, "search.support." + k, w.getKey(), w.getValue().title(), w.getValue().body(),
                        w.getValue().linkUrl(), w.getValue().linkLabel()))
                .orElse(new SupportCard(k, "search.support." + k))).orElse(null);

        SnapshotStore.Cursor cur = SnapshotStore.decode(req.cursor());
        if (cur != null && cur.page() >= props.getLimits().getMaxPages()) throw SearchMessages.bad(SearchMessages.DEPTH_EXCEEDED, "You have reached the end of the results.");

        // people / tags tabs are small lists, not paged snapshots
        if (tf == TypeFilter.PEOPLE || tf == TypeFilter.TAGS) {
            List<Section> sections = tf == TypeFilter.PEOPLE ? List.of(Section.people(peopleSection(viewer, a, limit))) : List.of(Section.tags(tagSection(a, limit)));
            int n = sections.get(0).people() != null ? sections.get(0).people().size() : sections.get(0).tags().size();
            Long qid = cur == null && !limitedQuery ? logs.log(viewer, a, n, n == 0) : null;
            return new SearchResponse(info(a, a.strict(), null, a.intent()), sections, List.of(), List.of(), card, null,
                    new Meta(ms(t0), props.getRanking().getActiveVersion(), null, qid == null ? null : qid.toString(), false, List.of(), n));
        }

        Computed comp = null;
        SnapshotStore.Snapshot snap = null;
        if (cur != null) snap = snapshots.load(cur.snapshotId()).orElse(null);
        boolean firstPage = cur == null;
        if (snap == null) {
            comp = compute(viewer, a, tf, req, st, degraded, card != null);
            List<SnapshotStore.Entry> entries = new ArrayList<>();
            for (Ranker.Scored s : comp.ordered()) entries.add(new SnapshotStore.Entry(s.c().contentType(), s.id(), s.score(), String.join(",", s.matchedOn())));
            Long qid = firstPage && !limitedQuery ? logs.log(viewer, a, entries.size(), entries.isEmpty()) : null;
            String snapId = snapshots.save(viewer, entries, qid == null ? null : qid.toString(), comp.correctedFrom(), comp.normalized(), comp.intent().name());
            snap = new SnapshotStore.Snapshot(snapId, entries, qid == null ? null : qid.toString(), comp.correctedFrom(), comp.normalized(), comp.intent().name());
            if (firstPage && viewer != null && st.historyEnabled() && !entries.isEmpty() && !limitedQuery) logs.remember(viewer, a.raw());
        }

        int offset = cur == null ? 0 : cur.offset();
        if (cur != null && snapshots.load(cur.snapshotId()).isEmpty() && cur.lastId() != null) {
            // keyset fallback: the snapshot expired; continue after (score, id) of the last item the client saw
            offset = keysetOffset(snap.entries(), cur.lastScore(), cur.lastId());
        }

        PageOut page = page(viewer, snap, offset, limit, a, comp, req.explain(), degraded);
        List<Section> sections = new ArrayList<>();
        List<TagRef> related = List.of();
        List<String> relatedSearches = List.of();
        if (firstPage && comp != null) {
            Intent intent = comp.intent();
            if (comp.primaryTag() != null && (intent == Intent.TAG || tf == TypeFilter.ALL && !comp.matchedTags().isEmpty() && a.strictTokens().size() <= 2 && intent != Intent.PERSON)) {
                sections.add(Section.tagCard(tagCard(viewer, comp.primaryTag())));
            }
            if (intent == Intent.PERSON || intent == Intent.NAVIGATIONAL) sections.add(Section.people(toPeople(comp.peopleHits().stream().limit(5).toList())));
            sections.add(Section.content(page.items()));
            if (tf == TypeFilter.ALL && intent != Intent.PERSON && intent != Intent.NAVIGATIONAL && !comp.peopleHits().isEmpty() && comp.peopleHits().get(0).score() >= 0.8) {
                sections.add(Section.people(toPeople(comp.peopleHits().stream().limit(3).toList())));
            }
            related = relatedTags(comp, page.items());
            if (page.items().isEmpty()) { related = zeroResultTags(a); }
            relatedSearches = card != null || limitedQuery ? List.of() : suggestions.related(a.strictTokens(), a.strict(), 5);
            if (tf == TypeFilter.ALL && intent != Intent.TAG && !related.isEmpty() && sections.stream().noneMatch(s -> "TAGS".equals(s.type()))) {
                sections.add(Section.tags(related.stream().limit(3).toList()));
            }
        } else {
            sections.add(Section.content(page.items()));
        }
        String next = page.nextOffset() < snap.entries().size() && page.lastScore() != null
                ? SnapshotStore.encode(new SnapshotStore.Cursor(snap.id(), page.nextOffset(), page.lastScore(), page.lastId(), (cur == null ? 0 : cur.page()) + 1)) : null;
        meters.timer("search.latency", "stage", "total").record(Duration.ofMillis(ms(t0)));
        if (page.items().isEmpty() && firstPage) meters.counter("search.zero_result").increment();
        String normalized = snap.normalized() == null ? a.strict() : snap.normalized();
        return new SearchResponse(info(a, normalized, snap.correctedFrom(), snap.intent() == null ? a.intent() : Intent.valueOf(snap.intent())),
                sections, relatedSearches, related, card, next,
                new Meta(ms(t0), props.getRanking().getActiveVersion(), snap.id(), snap.queryId(), !degraded.isEmpty(), List.copyOf(new LinkedHashSet<>(degraded)), snap.entries().size()));
    }

    // ════════════════════════════════════════════════════════════════════════════ compute

    Computed compute(UUID viewer, Analysis a, TypeFilter tf, Request req, QueryLogService.Settings st, List<String> degraded, boolean stricter) {
        Instant now = Instant.now();
        SearchProperties.Weights w = props.getRanking().active();

        // 1) tags the query resolves to
        TagResolution tr = resolveTags(a);
        Intent intent = a.intent();
        if (intent == Intent.TOPIC && tr.primary != null && a.strictTokens().size() <= 3 && tr.kinds.get(tr.primary.id()) != null && tr.kinds.get(tr.primary.id()) >= 1.0
                && String.join("_", a.strictTokens()).equals(tr.primary.canonicalKey())) intent = Intent.TAG;      // a bare word that IS a tag

        // 2) people (needed for PERSON / NAVIGATIONAL intent and the people block)
        List<PeopleSearch.Hit> peopleHits = List.of();
        try {
            peopleHits = people.search(a.strictTokens(), a.looseTokens(), a.mentionOperands(), viewer, 5);
        } catch (Exception e) { degraded.add("people"); }
        if (intent == Intent.TOPIC && a.strictTokens().size() == 1 && !peopleHits.isEmpty() && peopleHits.get(0).score() >= 1.0 && tr.primary == null) intent = Intent.NAVIGATIONAL;

        // 3) retrieval
        Set<String> types = typesOf(tf);
        Set<String> postTypes = tf == TypeFilter.PHOTOS ? Set.of("PHOTO") : Set.of();
        Instant since = sinceOf(req.time());
        int cap = props.getLimits().getCandidateCount();
        Map<UUID, Candidate> pool = new LinkedHashMap<>();
        String correctedFrom = null, normalized = a.strict();
        List<String> strictTokens = a.strictTokens(), looseTokens = a.stemTokens();

        if (intent == Intent.PERSON && !peopleHits.isEmpty()) {
            for (Candidate c : engine.byAuthor(peopleHits.get(0).id(), viewer, cap)) pool.put(c.contentId(), c);
        } else {
            EngineQuery base = new EngineQuery(Stage.STRICT_AND, strictTokens, looseTokens, a.phrases(), a.excludes(), tr.kinds.keySet(), List.of(), types, postTypes, since, req.language(), viewer, cap);
            merge(pool, engine.searchCandidates(base));
            boolean hasLex = !strictTokens.isEmpty() || !a.phrases().isEmpty();
            if (hasLex && pool.size() < props.getLimits().getMinCandidatesBeforeRelax()) {
                merge(pool, engine.searchCandidates(withStage(base, Stage.OR, List.of())));
            }
            // Cross-script (Sorani Arabic script <-> Latin): the other-script spellings join at the lower FUZZY weight only.
            if (hasLex && props.getCrossScript().isEnabled()) {
                try {
                    List<String> xs = ak.dev.nibras.app.search.text.CrossScript.expand(
                            ak.dev.nibras.app.search.text.CrossScript.table(props.getCrossScript().getTable()), strictTokens, props.getCrossScript().getMaxVariants());
                    if (!xs.isEmpty()) merge(pool, engine.searchCandidates(withStage(base, Stage.FUZZY, xs)));
                } catch (Exception e) { degraded.add("cross-script"); }
            }
            if (hasLex && pool.size() < props.getLimits().getMinCandidatesBeforeRelax()) {
                try {
                    Map<String, Integer> df = engine.documentFrequency(strictTokens);
                    List<String> unknown = strictTokens.stream().filter(t -> df.getOrDefault(t, 0) == 0 && df.getOrDefault(TextNormalizer.looseOfStrict(t), 0) == 0).toList();
                    List<String> fuzzy = new ArrayList<>();
                    Map<String, String> replace = new LinkedHashMap<>();
                    for (String t : unknown) {
                        List<String> sim = engine.similarTerms(t, 3, 0.45);
                        fuzzy.addAll(sim);
                        if (!sim.isEmpty()) replace.put(t, sim.get(0));
                    }
                    if (!fuzzy.isEmpty()) {
                        int before = pool.size();
                        merge(pool, engine.searchCandidates(withStage(base, Stage.FUZZY, fuzzy)));
                        // "Showing results for X": only when the original found (almost) nothing and the correction did
                        if (before < 3 && pool.size() > before && !replace.isEmpty() && a.mentionOperands().isEmpty()) {
                            List<String> corrected = strictTokens.stream().map(t -> replace.getOrDefault(t, t)).toList();
                            correctedFrom = a.raw();
                            normalized = String.join(" ", corrected);
                            strictTokens = corrected;
                            looseTokens = corrected.stream().map(t -> TextNormalizer.looseStemOfStrict(t, a.language())).toList();
                        }
                    }
                } catch (Exception e) { degraded.add("fuzzy"); log.debug("[SEARCH] fuzzy stage skipped: {}", e.getMessage()); }
            }
        }

        // 4) pre-rank (cheap, no Cassandra), keep the best PRESELECT
        List<Candidate> pre = new ArrayList<>(pool.values());
        pre.sort(Comparator.comparingDouble(this::preScore).reversed());
        if (stricter) pre.removeIf(c -> c.spam() >= 0.2 || c.quality() < 0.4);
        if (pre.size() > PRESELECT) pre = new ArrayList<>(pre.subList(0, PRESELECT));
        if (pre.isEmpty()) return new Computed(List.of(), normalized, correctedFrom, intent, tr.primary, tr.rows, peopleHits, Map.of());

        // 5) AUTHORITATIVE gate — fail closed
        List<UUID> ids = pre.stream().map(Candidate::contentId).toList();
        VisibilityGate.Verdict verdict;
        try { verdict = gate.check(viewer, ids); }
        catch (Exception e) {
            log.error("[SEARCH] visibility gate failed — returning nothing: {}", e.getMessage());
            degraded.add("visibility-gate");
            meters.counter("search.gate.failed").increment();
            return new Computed(List.of(), normalized, correctedFrom, intent, tr.primary, tr.rows, peopleHits, Map.of());
        }
        pre = pre.stream().filter(c -> verdict.allowed().containsKey(c.contentId())).toList();

        // 6) features: counters, social proof, personalization, feedback
        Map<UUID, PostCounterEntity> cnt = new HashMap<>();
        try { for (PostCounterEntity c : counters.findAllById(pre.stream().map(Candidate::contentId).toList())) cnt.put(c.getPostId(), c); }
        catch (Exception e) { degraded.add("engagement"); }
        Map<UUID, StoryDecision> decisions = Map.of();
        if (viewer != null) {
            try {
                RelationshipService.Graph graph = relationships.graphOf(viewer);
                EligibilityService.ViewerFilter f = eligibility.filterForRequest(viewer);
                List<SocialContextService.PostRef> refs = new ArrayList<>();
                for (Candidate c : pre) refs.add(new SocialContextService.PostRef(c.contentId(), c.authorId(), "POST", "REEL".equals(c.contentType()) ? ContentClass.REEL : ContentClass.GENERAL, "REEL".equals(c.contentType()), c.publishedAt()));
                decisions = social.assemble(graph, f, refs, now);
            } catch (Exception e) { degraded.add("social"); }
        }
        Map<UUID, Ranker.Extra> extras = new HashMap<>();
        for (Candidate c : pre) {
            PostCounterEntity k = cnt.get(c.contentId());
            Ranker.Counters counts = k == null ? Ranker.Counters.NONE : new Ranker.Counters(nz(k.getViewCount()), nz(k.getReactionCount()), nz(k.getCommentCount()), nz(k.getShareCount()), nz(k.getSaveCount()));
            StoryDecision d = decisions.get(c.contentId());
            boolean friend = d != null && d.type() != null && d.type().isFriendActivity();
            PostByIdEntity p = verdict.allowed().get(c.contentId());
            extras.put(c.contentId(), new Ranker.Extra(counts, p == null ? null : p.getTopicId(), friend ? d.socialBoost() : 0, friend ? d.type().name() : null, friend ? d.totalActorCount() : 0));
        }
        boolean personalize = viewer != null && st.personalizationEnabled();
        Set<Long> followedTags = Set.of();
        Set<String> languages = new HashSet<>();
        Map<Integer, Double> interests = new HashMap<>();
        if (personalize) {
            try {
                followedTags = tags.followedTagIds(viewer);
                ProfileLookup.Profile me = profiles.one(viewer);
                if (me != null && me.language() != null) languages.addAll(langCodes(me.language()));
                Map<Integer, TopicScoreStore.Score> sc = topics.of(viewer);
                double max = sc.values().stream().mapToDouble(s -> s.longTerm() + s.shortTerm()).max().orElse(1);
                for (Map.Entry<Integer, TopicScoreStore.Score> e : sc.entrySet()) interests.put(e.getKey(), max <= 0 ? 0 : (e.getValue().longTerm() + e.getValue().shortTerm()) / max);
            } catch (Exception e) { degraded.add("personalization"); personalize = false; }
        }
        String cluster = QueryLogService.cluster(a);
        Map<UUID, Double> fb = Map.of();
        Map<UUID, Ranker.SearchStats> stats = Map.of();
        try { fb = feedback.bonus(cluster, ids); stats = feedback.statsFor(ids); } catch (Exception e) { degraded.add("feedback"); }

        Map<UUID, Map<Long, Integer>> positions = tagPositions(pre.stream().map(Candidate::contentId).toList(), tr.kinds.keySet());
        FeedProperties.Ranking fr = feedProps.getRanking();
        Ranker.Context ctx = new Ranker.Context(a, w, now, tr.kinds, tr.specificity, tr.keys, positions, fb, stats, followedTags, languages, interests,
                personalize, a.strictTokens().size() <= 1, new Ranker.Priors(fr.getPriorLike(), fr.getPriorComment(), fr.getPriorShare(), fr.getPriorSave()), req.ablation());
        List<Ranker.Scored> ranked = Ranker.rank(pre, extras, ctx);
        ranked.removeIf(s -> !s.eligible());                       // the relevance gate: engagement can never rescue an irrelevant item

        // 7) sort option, then composition (diversity + test pool)
        String sort = req.sort() == null ? "relevance" : req.sort().toLowerCase(Locale.ROOT);
        if ("newest".equals(sort)) ranked.sort(Comparator.comparing((Ranker.Scored s) -> s.c().publishedAt()).reversed());
        else if ("most_liked".equals(sort) || "most-liked".equals(sort)) ranked.sort(Comparator.comparingLong((Ranker.Scored s) -> s.extra().counters().likes()).reversed());
        List<Ranker.Scored> ordered = "relevance".equals(sort)
                ? Diversifier.compose(ranked, props.getLimits().getDefaultPageSize(), w.getPerCreatorCap(), w.getTestPoolShare(), a.strictTokens().size() <= 1)
                : ranked;
        Map<UUID, Ranker.Scored> byId = new HashMap<>();
        for (Ranker.Scored s : ordered) byId.put(s.id(), s);
        return new Computed(ordered, normalized, correctedFrom, intent, tr.primary, tr.rows, peopleHits, byId);
    }

    private static void merge(Map<UUID, Candidate> pool, List<Candidate> more) {
        for (Candidate c : more) pool.merge(c.contentId(), c, (old, nw) -> new Candidate(old.contentType(), old.contentId(), old.authorId(), old.postType(), old.language(), old.caption(),
                old.tagsText(), old.ocr(), old.asr(), old.alt(), old.place(), old.publishedAt(), old.thumbnailUrl(), old.durationSec(), old.quality(), old.spam(), old.spamReasons(), old.dupKey(),
                old.enrichmentState(), Math.max(old.strictRank(), nw.strictRank()), Math.max(old.looseRank(), nw.looseRank()), Math.max(old.fuzzyRank(), nw.fuzzyRank()),
                old.bestTagPosition() != null ? old.bestTagPosition() : nw.bestTagPosition(), old.source()));
    }

    private static EngineQuery withStage(EngineQuery q, Stage s, List<String> fuzzy) {
        return new EngineQuery(s, q.strictTokens(), q.looseTokens(), q.phrases(), q.excludes(), q.tagIds(), fuzzy, q.contentTypes(), q.postTypes(), q.since(), q.language(), q.viewer(), q.limit());
    }

    private double preScore(Candidate c) {
        double tag = c.bestTagPosition() == null ? 0 : TagExtractor.slotWeight(c.bestTagPosition());
        double ageDays = Math.max(0, Duration.between(c.publishedAt(), Instant.now()).toHours() / 24.0);
        return Math.max(c.strictRank(), Math.max(c.looseRank() * 0.7, c.fuzzyRank() * 0.45)) + 0.5 * tag + 0.1 * c.quality() + 0.05 * Math.pow(0.5, ageDays / 30.0) - 0.3 * c.spam();
    }

    // ════════════════════════════════════════════════════════════════════════════ tags in the query

    static final class TagResolution {
        final Map<Long, Double> kinds = new LinkedHashMap<>();
        final Map<Long, Double> specificity = new HashMap<>();
        final Map<Long, String> keys = new HashMap<>();
        final List<TagService.TagRow> rows = new ArrayList<>();
        TagService.TagRow primary;
    }

    TagResolution resolveTags(Analysis a) {
        TagResolution tr = new TagResolution();
        Set<String> strictKeys = new LinkedHashSet<>(), looseKeys = new LinkedHashSet<>();
        for (String op : a.tagOperands()) { strictKeys.add(op); looseKeys.add(TextNormalizer.looseOfStrict(op).replace("_", "")); }
        List<String> toks = a.strictTokens();
        if (!toks.isEmpty() && toks.size() <= 4) { String joined = String.join("_", toks); strictKeys.add(joined); looseKeys.add(TextNormalizer.looseOfStrict(joined).replace("_", "")); }
        for (String t : toks) if (t.length() >= 2) { strictKeys.add(t); looseKeys.add(TextNormalizer.looseOfStrict(t)); }
        if (strictKeys.isEmpty()) return tr;

        Map<Long, TagService.TagRow> found = new LinkedHashMap<>();
        Map<Long, Double> kinds = new LinkedHashMap<>();
        String cols = "t.id, t.canonical_key, t.loose_key, t.display_name, t.kind, t.language, t.script, t.status, t.merged_into, t.topic_id";
        String open = "t.merged_into IS NULL AND t.status IN ('ACTIVE','PENDING_REVIEW','RESTRICTED')";
        collect(jdbc.queryForList("SELECT " + cols + " FROM tags t WHERE " + open + " AND t.canonical_key IN (:k)", Map.of("k", strictKeys)), found, kinds, 1.0);
        collect(jdbc.queryForList("SELECT " + cols + " FROM tag_aliases a JOIN tags t ON t.id = a.tag_id WHERE a.approved = true AND " + open + " AND a.alias_key IN (:k)", Map.of("k", strictKeys)), found, kinds, 0.9);
        collect(jdbc.queryForList("SELECT " + cols + " FROM tags t WHERE " + open + " AND t.loose_key IN (:l)", Map.of("l", looseKeys)), found, kinds, 0.75);
        if (a.intent() == Intent.TAG && !a.tagOperands().isEmpty() && kinds.isEmpty()) {
            collect(jdbc.queryForList("SELECT " + cols + " FROM tags t WHERE t.status = 'ACTIVE' AND t.merged_into IS NULL AND t.canonical_key LIKE :p ORDER BY t.canonical_key LIMIT 5",
                    Map.of("p", a.tagOperands().get(0).replace("_", "\\_") + "%")), found, kinds, 0.5);
        }
        // restricted and pending-review tags are searchable by EXACT match only
        for (Iterator<Map.Entry<Long, Double>> it = kinds.entrySet().iterator(); it.hasNext(); ) {
            Map.Entry<Long, Double> e = it.next();
            TagService.TagRow row = found.get(e.getKey());
            if ((row.status() == TagService.Status.RESTRICTED || row.status() == TagService.Status.PENDING_REVIEW) && e.getValue() < 1.0) it.remove();
        }
        if (kinds.isEmpty()) return tr;
        long n = Math.max(1, engine.documentCount());
        Map<Long, Long> counts = tags.postCounts(kinds.keySet());
        for (Map.Entry<Long, Double> e : kinds.entrySet()) {
            TagService.TagRow row = found.get(e.getKey());
            tr.kinds.put(e.getKey(), e.getValue());
            tr.keys.put(e.getKey(), row.canonicalKey());
            tr.rows.add(row);
            double df = counts.getOrDefault(e.getKey(), 0L);
            tr.specificity.put(e.getKey(), Math.max(0, Math.min(1, Math.log((n + 1.0) / (df + 1.0)) / Math.log(n + 1.0))));
        }
        tr.primary = tr.rows.stream().max(Comparator.comparingDouble((TagService.TagRow r) -> tr.kinds.get(r.id())).thenComparing(r -> counts.getOrDefault(r.id(), 0L))).orElse(null);
        return tr;
    }

    private static void collect(List<Map<String, Object>> rows, Map<Long, TagService.TagRow> found, Map<Long, Double> kinds, double kind) {
        for (Map<String, Object> r : rows) {
            long id = ((Number) r.get("id")).longValue();
            if (kinds.containsKey(id)) continue;                        // the strongest kind wins (queries run strongest first)
            found.put(id, new TagService.TagRow(id, (String) r.get("canonical_key"), (String) r.get("loose_key"), (String) r.get("display_name"), (String) r.get("kind"),
                    (String) r.get("language"), (String) r.get("script"), TagService.Status.valueOf((String) r.get("status")),
                    r.get("merged_into") == null ? null : ((Number) r.get("merged_into")).longValue(), r.get("topic_id") == null ? null : ((Number) r.get("topic_id")).intValue()));
            kinds.put(id, kind);
        }
    }

    private Map<UUID, Map<Long, Integer>> tagPositions(List<UUID> ids, Set<Long> tagIds) {
        if (ids.isEmpty() || tagIds.isEmpty()) return Map.of();
        Map<UUID, Map<Long, Integer>> out = new HashMap<>();
        jdbc.query("SELECT content_id, tag_id, position FROM content_tags WHERE content_id IN (:ids) AND tag_id IN (:tags)",
                new MapSqlParameterSource("ids", ids).addValue("tags", tagIds), rs -> {
                    out.computeIfAbsent(rs.getObject(1, UUID.class), k -> new HashMap<>()).put(rs.getLong(2), rs.getInt(3));
                });
        return out;
    }

    // ════════════════════════════════════════════════════════════════════════════ paging and presentation

    record PageOut(List<ContentItem> items, int nextOffset, Double lastScore, UUID lastId) { }

    PageOut page(UUID viewer, SnapshotStore.Snapshot snap, int offset, int limit, Analysis a, Computed comp, boolean explain, List<String> degraded) {
        List<SnapshotStore.Entry> entries = snap.entries();
        List<SnapshotStore.Entry> taken = new ArrayList<>();
        Map<UUID, PostByIdEntity> posts = new LinkedHashMap<>();
        int i = Math.min(offset, entries.size());
        // fill the page with items that pass the gate NOW; an item denied since the snapshot was taken is skipped, not shown
        while (taken.size() < limit && i < entries.size()) {
            int to = Math.min(entries.size(), i + Math.max(limit, 10));
            List<SnapshotStore.Entry> chunk = entries.subList(i, to);
            VisibilityGate.Verdict v;
            try { v = gate.check(viewer, chunk.stream().map(SnapshotStore.Entry::id).toList()); }
            catch (Exception e) { degraded.add("visibility-gate"); log.error("[SEARCH] page gate failed — page is empty: {}", e.getMessage()); return new PageOut(List.of(), entries.size(), null, null); }
            for (SnapshotStore.Entry e : chunk) {
                i++;
                if (v.allowed().containsKey(e.id())) { taken.add(e); posts.put(e.id(), v.allowed().get(e.id())); }
                if (taken.size() >= limit) break;
            }
        }
        if (taken.isEmpty()) return new PageOut(List.of(), Math.max(i, entries.size()), null, null);

        List<UUID> ids = taken.stream().map(SnapshotStore.Entry::id).toList();
        Map<UUID, FeedItemResponse> hydrated = new HashMap<>();
        try { for (FeedItemResponse f : hydrator.hydrateByIds(ids)) hydrated.put(f.id(), f); } catch (Exception e) { degraded.add("hydration"); }
        Map<UUID, ProfileLookup.Profile> authors = profiles.bulk(posts.values().stream().map(PostByIdEntity::getAuthorId).filter(Objects::nonNull).distinct().toList());
        Map<UUID, List<String>> tagNames = tagNamesOf(ids);
        Map<UUID, Social> labels = socialLabels(viewer, posts.values(), degraded);

        Set<String> qStrict = new HashSet<>(a.strictTokens()), qLoose = new HashSet<>(a.stemTokens());
        if (comp != null && comp.normalized() != null && !comp.normalized().equals(a.strict()) && comp.correctedFrom() != null) {
            for (String t : comp.normalized().split(" ")) { qStrict.add(t); qLoose.add(TextNormalizer.looseStemOfStrict(t, a.language())); }
        }
        for (String t : a.tagOperands()) for (String w : t.split("_")) { qStrict.add(w); qLoose.add(TextNormalizer.looseStemOfStrict(w, a.language())); }
        for (String ph : a.phrases()) for (String w : ph.split(" ")) { qStrict.add(w); qLoose.add(TextNormalizer.looseStemOfStrict(w, a.language())); }

        List<ContentItem> items = new ArrayList<>();
        for (SnapshotStore.Entry e : taken) {
            PostByIdEntity p = posts.get(e.id());
            FeedItemResponse fi = hydrated.get(e.id());
            if (p == null || fi == null) continue;                  // not servable any more: never shown
            String caption = TagExtractor.withoutTags(p.getTextContent());
            if (caption.length() > 280) caption = caption.substring(0, 280);
            List<Highlight> hl = new ArrayList<>();
            List<Highlighter.Range> ranges = Highlighter.ranges(caption, qStrict, qLoose, a.language());
            if (!ranges.isEmpty()) hl.add(new Highlight("caption", ranges.stream().map(r -> new int[]{r.start(), r.end()}).toList()));
            List<String> matched = e.matched() == null || e.matched().isBlank() ? List.of() : Arrays.asList(e.matched().split(","));
            ProfileLookup.Profile pr = authors.get(p.getAuthorId());
            Author au = pr == null ? null : new Author(pr.id(), pr.username(), pr.displayName(), pr.avatarUrl(), pr.verified());
            Map<String, Object> ex = null;
            if (explain && comp != null && comp.byId().get(e.id()) != null) {
                Ranker.Scored s = comp.byId().get(e.id());
                ex = new LinkedHashMap<>(); ex.put("score", s.score()); ex.put("parts", s.parts()); ex.put("agreement", s.agreement()); ex.put("spamPenalty", s.spamPenalty()); ex.put("testPool", s.testPool());
            }
            items.add(new ContentItem(e.type(), e.id(), au, caption, tagNames.getOrDefault(e.id(), List.of()), fi.mediaUrl(), null, matched, hl, labels.get(e.id()), fi, ex));
        }
        SnapshotStore.Entry last = taken.get(taken.size() - 1);
        return new PageOut(items, i, last.score(), last.id());
    }

    private Map<UUID, Social> socialLabels(UUID viewer, Collection<PostByIdEntity> posts, List<String> degraded) {
        if (viewer == null || posts.isEmpty()) return Map.of();
        try {
            RelationshipService.Graph graph = relationships.graphOf(viewer);
            EligibilityService.ViewerFilter f = eligibility.filterForRequest(viewer);
            List<SocialContextService.PostRef> refs = new ArrayList<>();
            for (PostByIdEntity p : posts) refs.add(new SocialContextService.PostRef(p.getId(), p.getAuthorId(), "POST", "REEL".equalsIgnoreCase(p.getPostType()) ? ContentClass.REEL : ContentClass.GENERAL, "REEL".equalsIgnoreCase(p.getPostType()), p.getCreatedAt()));
            Map<UUID, Social> out = new HashMap<>();
            for (Map.Entry<UUID, StoryDecision> e : social.assemble(graph, f, refs, Instant.now()).entrySet()) {
                StoryDecision d = e.getValue();
                if (d != null && d.type() != null && d.type().isFriendActivity()) out.put(e.getKey(), new Social(d.type().name(), d.totalActorCount()));
            }
            return out;
        } catch (Exception e) { degraded.add("social"); return Map.of(); }
    }

    private Map<UUID, List<String>> tagNamesOf(List<UUID> ids) {
        Map<UUID, List<String>> out = new HashMap<>();
        if (ids.isEmpty()) return out;
        jdbc.query("SELECT ct.content_id, t.display_name FROM content_tags ct JOIN tags t ON t.id = ct.tag_id WHERE ct.content_id IN (:ids) AND t.status IN ('ACTIVE','RESTRICTED','PENDING_REVIEW') ORDER BY ct.position",
                Map.of("ids", ids), rs -> { out.computeIfAbsent(rs.getObject(1, UUID.class), k -> new ArrayList<>()).add(rs.getString(2)); });
        return out;
    }

    // ── sections ──

    private TagCard tagCard(UUID viewer, TagService.TagRow t) {
        boolean following = viewer != null && tags.follows(viewer, t.id());
        return new TagCard(t.canonicalKey(), "#" + t.displayName(), tags.postCount(t.id()), t.status().name(), following, descriptionOf(t.id()), false);
    }

    private Map<String, String> descriptionOf(long tagId) {
        try {
            String json = jdbc.queryForObject("SELECT description::text FROM tags WHERE id = :id", Map.of("id", tagId), String.class);
            if (json == null) return Map.of();
            Map<String, String> m = new LinkedHashMap<>();
            new com.fasterxml.jackson.databind.ObjectMapper().readTree(json).fields().forEachRemaining(e -> m.put(e.getKey(), e.getValue().asText()));
            return m;
        } catch (Exception e) { return Map.of(); }
    }

    List<PersonItem> toPeople(List<PeopleSearch.Hit> hits) {
        Map<UUID, ProfileLookup.Profile> pr = profiles.bulk(hits.stream().map(PeopleSearch.Hit::id).toList());
        List<PersonItem> out = new ArrayList<>();
        for (PeopleSearch.Hit h : hits) {
            ProfileLookup.Profile p = pr.get(h.id());
            if (p == null) continue;
            out.add(new PersonItem(h.id(), h.username(), p.displayName(), p.avatarUrl(), p.verified(), h.matchedOn()));
        }
        return out;
    }

    private List<PersonItem> peopleSection(UUID viewer, Analysis a, int limit) { return toPeople(people.search(a.strictTokens(), a.looseTokens(), a.mentionOperands(), viewer, limit)); }

    private List<TagRef> tagSection(Analysis a, int limit) {
        String q = a.tagOperands().isEmpty() ? String.join("_", a.strictTokens()) : a.tagOperands().get(0);
        List<TagRef> out = new ArrayList<>();
        for (TagService.Suggestion s : tags.suggest(q, limit)) out.add(new TagRef(s.tag().canonicalKey(), "#" + s.tag().displayName(), s.postCount(), s.tag().status().name()));
        return out;
    }

    private List<TagRef> relatedTags(Computed comp, List<ContentItem> items) {
        List<TagRef> out = new ArrayList<>();
        if (comp.primaryTag() != null) {
            for (TagService.Related r : tags.related(comp.primaryTag().id(), props.getTags().getRelatedLimit())) out.add(new TagRef(r.tag().canonicalKey(), "#" + r.tag().displayName(), 0, r.tag().status().name()));
        }
        if (out.isEmpty()) {                       // fall back to the tags the top results carry
            Map<String, Integer> freq = new LinkedHashMap<>();
            for (ContentItem it : items) for (String t : it.tags()) freq.merge(t, 1, Integer::sum);
            freq.entrySet().stream().sorted(Map.Entry.<String, Integer>comparingByValue().reversed()).limit(5)
                    .forEach(e -> { TextNormalizer.TagKeys k = TextNormalizer.tagKeys(e.getKey()); if (k != null) out.add(new TagRef(k.canonical(), "#" + e.getKey(), 0, "ACTIVE")); });
        }
        return out;
    }

    /** Never an empty page without something to try next (spec §6). */
    private List<TagRef> zeroResultTags(Analysis a) {
        String probe = a.strictTokens().isEmpty() ? (a.tagOperands().isEmpty() ? "" : a.tagOperands().get(0)) : a.strictTokens().get(0);
        if (probe.isBlank()) return List.of();
        List<TagRef> out = new ArrayList<>();
        for (TagService.Suggestion s : tags.suggest(probe, 5)) out.add(new TagRef(s.tag().canonicalKey(), "#" + s.tag().displayName(), s.postCount(), s.tag().status().name()));
        return out;
    }

    // ════════════════════════════════════════════════════════════════════════════ tag pages

    public record TagPage(TagCard tag, List<ContentItem> items, List<TagRef> related, String nextCursor, boolean blocked) { }

    /** A tag's page content: tab = top (ranked like search with the tag as an exact intent) or recent. */
    public TagPage tagContent(UUID viewer, String key, String tab, String type, String cursor, int limitIn) {
        TagService.TagRow t = tags.resolveKey(key).orElseThrow(SearchMessages::notFound);
        if (!t.searchable() || tags.isBanned(new TextNormalizer.TagKeys(t.canonicalKey(), t.looseKey(), t.displayName()))) throw SearchMessages.notFound();
        int limit = Math.max(1, Math.min(limitIn <= 0 ? props.getLimits().getDefaultPageSize() : limitIn, props.getLimits().getMaxPageSize()));
        TypeFilter tf = parseType(type == null || type.isBlank() ? "all" : type);
        Request req = new Request("#" + t.canonicalKey(), tf.name().toLowerCase(Locale.ROOT), null, null, "recent".equalsIgnoreCase(tab) ? "newest" : "relevance", cursor, limit, false);
        SearchResponse r = search(viewer, req);
        List<ContentItem> items = r.sections().stream().filter(s -> "CONTENT".equals(s.type())).findFirst().map(Section::items).orElse(List.of());
        return new TagPage(tagCard(viewer, t), items, r.relatedTags(), r.nextCursor(), false);
    }

    // ════════════════════════════════════════════════════════════════════════════ helpers

    private static int keysetOffset(List<SnapshotStore.Entry> entries, double lastScore, UUID lastId) {
        for (int i = 0; i < entries.size(); i++) {
            SnapshotStore.Entry e = entries.get(i);
            if (e.id().equals(lastId)) return i + 1;
        }
        for (int i = 0; i < entries.size(); i++) if (entries.get(i).score() < lastScore) return i;
        return entries.size();
    }

    static TypeFilter parseType(String t) {
        if (t == null || t.isBlank() || "all".equalsIgnoreCase(t) || "top".equalsIgnoreCase(t)) return TypeFilter.ALL;
        return switch (t.toLowerCase(Locale.ROOT)) {
            case "reels", "reel" -> TypeFilter.REELS;
            case "posts", "post" -> TypeFilter.POSTS;
            case "photos", "photo" -> TypeFilter.PHOTOS;
            case "people", "person", "users" -> TypeFilter.PEOPLE;
            case "tags", "tag" -> TypeFilter.TAGS;
            default -> throw SearchMessages.bad(SearchMessages.TYPE_UNSUPPORTED, "That kind of search is not available.");
        };
    }

    private static Set<String> typesOf(TypeFilter tf) {
        return switch (tf) { case REELS -> Set.of("REEL"); case POSTS, PHOTOS -> Set.of("POST"); default -> Set.of(); };
    }

    private static Instant sinceOf(String time) {
        if (time == null) return null;
        return switch (time.toLowerCase(Locale.ROOT)) {
            case "24h", "day" -> Instant.now().minus(Duration.ofHours(24));
            case "7d", "week" -> Instant.now().minus(Duration.ofDays(7));
            case "30d", "month" -> Instant.now().minus(Duration.ofDays(30));
            default -> null;
        };
    }

    private static Set<String> langCodes(String code) {
        String c = code.toLowerCase(Locale.ROOT);
        return switch (c) { case "ku" -> Set.of("ckb", "kmr"); case "en", "ar", "ckb", "kmr" -> Set.of(c); default -> Set.of(c); };
    }

    private static long nz(Long v) { return v == null ? 0 : v; }
    private static long ms(long t0) { return (System.nanoTime() - t0) / 1_000_000; }
    private static QueryInfo info(Analysis a, String normalized, String corrected, Intent intent) { return new QueryInfo(a.raw(), normalized, a.language(), intent.name(), corrected); }
}
