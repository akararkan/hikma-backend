package ak.dev.nibras.app.search.eval;

import java.util.*;

/**
 * Offline relevance metrics (spec §15.1), pure. Grades are 0 irrelevant, 1 related, 2 good, 3 perfect.
 * "Relevant" for recall / precision / MRR means grade ≥ 2 (good or better) unless a threshold is given.
 */
public final class RelevanceMetrics {

    private RelevanceMetrics() { }

    public static double dcg(List<Integer> grades, int k) {
        double s = 0;
        for (int i = 0; i < Math.min(k, grades.size()); i++) s += (Math.pow(2, grades.get(i)) - 1) / (Math.log(i + 2) / Math.log(2));
        return s;
    }

    /** NDCG@k: DCG of the ranking over the DCG of the ideal ordering of ALL judged items for the query. 0 when nothing relevant is judged. */
    public static double ndcg(List<UUID> ranked, Map<UUID, Integer> judged, int k) {
        List<Integer> got = new ArrayList<>();
        for (int i = 0; i < Math.min(k, ranked.size()); i++) got.add(judged.getOrDefault(ranked.get(i), 0));
        List<Integer> ideal = new ArrayList<>(judged.values());
        ideal.sort(Comparator.reverseOrder());
        double idcg = dcg(ideal, k);
        return idcg == 0 ? 0 : dcg(got, k) / idcg;
    }

    /** Reciprocal rank of the first relevant result (0 if none). */
    public static double mrr(List<UUID> ranked, Map<UUID, Integer> judged, int minGrade) {
        for (int i = 0; i < ranked.size(); i++) if (judged.getOrDefault(ranked.get(i), 0) >= minGrade) return 1.0 / (i + 1);
        return 0;
    }

    /** Share of the relevant judged items found in the top k. */
    public static double recall(List<UUID> ranked, Map<UUID, Integer> judged, int k, int minGrade) {
        long relevant = judged.values().stream().filter(g -> g >= minGrade).count();
        if (relevant == 0) return 0;
        long found = ranked.stream().limit(k).filter(id -> judged.getOrDefault(id, 0) >= minGrade).count();
        return (double) found / relevant;
    }

    /** Share of the top k that is relevant (k fixed, so a short list is penalised). */
    public static double precision(List<UUID> ranked, Map<UUID, Integer> judged, int k, int minGrade) {
        long found = ranked.stream().limit(k).filter(id -> judged.getOrDefault(id, 0) >= minGrade).count();
        return (double) found / k;
    }

    /** One query's judged set and what the engine returned. */
    public record QueryRun(String query, String language, String intent, List<UUID> ranked, Map<UUID, Integer> judged) { }

    public record Summary(String group, int queries, double ndcg10, double mrr, double recall50, double precision5, double zeroResultRate) { }

    public static Summary summarize(String group, List<QueryRun> runs) {
        if (runs.isEmpty()) return new Summary(group, 0, 0, 0, 0, 0, 0);
        double n = 0, m = 0, r = 0, p = 0, z = 0;
        for (QueryRun q : runs) {
            n += ndcg(q.ranked(), q.judged(), 10);
            m += mrr(q.ranked(), q.judged(), 2);
            r += recall(q.ranked(), q.judged(), 50, 2);
            p += precision(q.ranked(), q.judged(), 5, 2);
            if (q.ranked().isEmpty()) z++;
        }
        int c = runs.size();
        return new Summary(group, c, round(n / c), round(m / c), round(r / c), round(p / c), round(z / c));
    }

    private static double round(double v) { return Math.round(v * 1000.0) / 1000.0; }

    /** Overall plus one row per language and per intent. */
    public static List<Summary> report(List<QueryRun> runs) {
        List<Summary> out = new ArrayList<>();
        out.add(summarize("ALL", runs));
        Map<String, List<QueryRun>> byLang = new TreeMap<>(), byIntent = new TreeMap<>();
        for (QueryRun q : runs) { byLang.computeIfAbsent(q.language(), k -> new ArrayList<>()).add(q); byIntent.computeIfAbsent(q.intent(), k -> new ArrayList<>()).add(q); }
        byLang.forEach((k, v) -> out.add(summarize("lang:" + k, v)));
        byIntent.forEach((k, v) -> out.add(summarize("intent:" + k, v)));
        return out;
    }
}
