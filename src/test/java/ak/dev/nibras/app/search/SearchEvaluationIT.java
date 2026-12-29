package ak.dev.nibras.app.search;

import ak.dev.nibras.app.search.SyntheticCorpus.Doc;
import ak.dev.nibras.app.search.SyntheticCorpus.Q;
import ak.dev.nibras.app.search.api.SearchDtos.SearchResponse;
import ak.dev.nibras.app.search.api.SearchService;
import ak.dev.nibras.app.search.eval.RelevanceMetrics;
import ak.dev.nibras.app.search.rank.Ranker;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Offline relevance evaluation (spec §15.1) on the SYNTHETIC four-language set: NDCG@10, MRR, Recall@50, precision@5 and
 * zero-result rate, per language and intent, with the spec's ablations. The numbers describe this tiny synthetic set and nothing
 * else; they are written to docs/search/SEARCH_EVALUATION.md when {@code -Dsearch.eval.out=<path>} is given.
 */
class SearchEvaluationIT {

    SearchKit k;
    final Map<String, UUID> ids = new LinkedHashMap<>();

    @BeforeEach void open() {
        k = SearchKit.open();
        for (Doc d : SyntheticCorpus.docs()) ids.put(d.key(), k.add(d.key(), UUID.randomUUID(), d.caption(), "EMBEDDED", d.views(), d.likes(), d.comments(), d.shares(), d.saves(), d.ageDays()));
    }
    @AfterEach void close() { if (k != null) k.close(); }

    List<RelevanceMetrics.QueryRun> run(Ranker.Ablation ab, UUID viewer) {
        List<RelevanceMetrics.QueryRun> runs = new ArrayList<>();
        for (Q q : SyntheticCorpus.queries()) {
            SearchResponse r = k.search.search(viewer, new SearchService.Request(q.text(), "all", null, null, null, null, 50, false, ab));
            Map<UUID, Integer> judged = new HashMap<>();
            q.grades().forEach((key, g) -> judged.put(ids.get(key), g));
            runs.add(new RelevanceMetrics.QueryRun(q.text(), q.lang(), q.intent(), k.ids(r), judged));
        }
        return runs;
    }

    /** Same ranking, but only grade ≥ 2 documents count as relevant (cross-language "related" documents, grade 1, are dropped). */
    static List<RelevanceMetrics.QueryRun> sameLanguageOnly(List<RelevanceMetrics.QueryRun> runs) {
        List<RelevanceMetrics.QueryRun> out = new ArrayList<>();
        for (RelevanceMetrics.QueryRun r : runs) { Map<UUID, Integer> j = new HashMap<>(); r.judged().forEach((id, g) -> { if (g >= 2) j.put(id, g); }); out.add(new RelevanceMetrics.QueryRun(r.query(), r.language(), r.intent(), r.ranked(), j)); }
        return out;
    }

    static final Ranker.Ablation NONE = Ranker.Ablation.NONE;
    // baseline = lexical strict matching only: no loose forms, no alias matches, no agreement, no engagement, no personalization, no feedback
    static final Ranker.Ablation BASELINE = new Ranker.Ablation(true, true, true, true, true, true);

    @Test void evaluate() throws Exception {
        UUID viewer = UUID.randomUUID();
        Map<String, List<RelevanceMetrics.Summary>> table = new LinkedHashMap<>();
        table.put("baseline (strict lexical only)", RelevanceMetrics.report(run(BASELINE, null)));
        table.put("final (all components)", RelevanceMetrics.report(run(NONE, null)));
        table.put("final, with a signed-in viewer", RelevanceMetrics.report(run(NONE, viewer)));
        table.put("baseline, same-language relevance only (grade ≥ 2)", RelevanceMetrics.report(sameLanguageOnly(run(BASELINE, null))));
        table.put("final, same-language relevance only (grade ≥ 2)", RelevanceMetrics.report(sameLanguageOnly(run(NONE, null))));
        table.put("− loose forms", RelevanceMetrics.report(run(new Ranker.Ablation(true, false, false, false, false, false), null)));
        table.put("− alias matches", RelevanceMetrics.report(run(new Ranker.Ablation(false, true, false, false, false, false), null)));
        table.put("− agreement multiplier", RelevanceMetrics.report(run(new Ranker.Ablation(false, false, true, false, false, false), null)));
        table.put("− engagement", RelevanceMetrics.report(run(new Ranker.Ablation(false, false, false, true, false, false), null)));
        table.put("− personalization (viewer)", RelevanceMetrics.report(run(new Ranker.Ablation(false, false, false, false, true, false), viewer)));
        table.put("− feedback bonus", RelevanceMetrics.report(run(new Ranker.Ablation(false, false, false, false, false, true), null)));

        RelevanceMetrics.Summary base = table.get("baseline (strict lexical only)").get(0), fin = table.get("final (all components)").get(0);
        // sanity floors, deliberately conservative: they guard against regressions, they do not certify quality
        assertTrue(fin.ndcg10() >= base.ndcg10(), "the full system must not be worse than strict lexical alone: " + fin + " vs " + base);
        assertTrue(fin.zeroResultRate() <= base.zeroResultRate());
        assertTrue(fin.mrr() >= 0.5, "MRR " + fin.mrr());

        // latency of the in-process pipeline (PostgreSQL real, Cassandra / Redis mocked) on this small corpus
        List<Long> took = new ArrayList<>();
        for (int rep = 0; rep < 3; rep++) for (Q q : SyntheticCorpus.queries()) took.add(k.search.search(null, new SearchService.Request(q.text(), "all", null, null, null, null, 20, false)).meta().tookMs());
        Collections.sort(took);
        long p50 = took.get(took.size() / 2), p95 = took.get((int) (took.size() * 0.95));
        List<Long> sug = new ArrayList<>();
        String[] prefixes = {"ba", "bak", "ph", "oli", "ci", "ح", "خب", "قە", "نا", "dîr", "mez", "#ol", "#fo"};
        k.suggestions.refresh();
        for (int rep = 0; rep < 20; rep++) for (String p : prefixes) { long t0 = System.nanoTime(); k.suggestions.suggest(null, p, Set.of(), 8); sug.add((System.nanoTime() - t0) / 1_000_000); }
        Collections.sort(sug);

        StringBuilder md = new StringBuilder();
        md.append("| System | Queries | NDCG@10 | MRR | Recall@50 | Precision@5 | Zero-result |\n|---|---|---|---|---|---|---|\n");
        table.forEach((name, rows) -> { RelevanceMetrics.Summary s = rows.get(0); md.append(String.format("| %s | %d | %.3f | %.3f | %.3f | %.3f | %.3f |%n", name, s.queries(), s.ndcg10(), s.mrr(), s.recall50(), s.precision5(), s.zeroResultRate())); });
        md.append("\n**Final system by language and intent**\n\n| Group | Queries | NDCG@10 | MRR | Recall@50 | Precision@5 | Zero-result |\n|---|---|---|---|---|---|---|\n");
        for (RelevanceMetrics.Summary s : table.get("final (all components)")) md.append(String.format("| %s | %d | %.3f | %.3f | %.3f | %.3f | %.3f |%n", s.group(), s.queries(), s.ndcg10(), s.mrr(), s.recall50(), s.precision5(), s.zeroResultRate()));
        md.append("\n**Baseline by language and intent**\n\n| Group | Queries | NDCG@10 | MRR | Recall@50 | Precision@5 | Zero-result |\n|---|---|---|---|---|---|---|\n");
        for (RelevanceMetrics.Summary s : table.get("baseline (strict lexical only)")) md.append(String.format("| %s | %d | %.3f | %.3f | %.3f | %.3f | %.3f |%n", s.group(), s.queries(), s.ndcg10(), s.mrr(), s.recall50(), s.precision5(), s.zeroResultRate()));
        md.append(String.format("%n**Latency on this machine (in-process; PostgreSQL real, Cassandra and Redis mocked; %d documents)**%n%n| Path | samples | p50 | p95 |%n|---|---|---|---|%n| search (server-side `tookMs`) | %d | %d ms | %d ms |%n| suggest (no cache) | %d | %d ms | %d ms |%n",
                SyntheticCorpus.docs().size(), took.size(), p50, p95, sug.size(), sug.get(sug.size() / 2), sug.get((int) (sug.size() * 0.95))));
        System.out.println("\n=== SEARCH EVALUATION (synthetic) ===\n" + md);
        String out = System.getProperty("search.eval.out");
        if (out != null && !out.isBlank()) Files.writeString(Path.of(out), md.toString());
    }
}
