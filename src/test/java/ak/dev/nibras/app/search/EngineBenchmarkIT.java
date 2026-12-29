package ak.dev.nibras.app.search;

import ak.dev.nibras.app.search.SyntheticCorpus.Doc;
import ak.dev.nibras.app.search.SyntheticCorpus.Q;
import ak.dev.nibras.app.search.eval.RelevanceMetrics;
import ak.dev.nibras.app.search.index.SearchEngine;
import ak.dev.nibras.app.search.text.QueryAnalyzer;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

/**
 * Phase-0 engine benchmark (spec §1.7): PostgreSQL full-text + trigram behind the SearchEngine port, versus the Elasticsearch that
 * already runs in this stack with ITS OWN language analyzers (arabic, sorani, english, standard) on the same synthetic four-language
 * golden set. Retrieval + ordering only (no ranking policy, no gate) — the question is which engine finds the right documents, not
 * which ranker is better. Off by default: {@code -Dsearch.bench.es=true} (needs Elasticsearch on localhost:9200; the temporary index is
 * deleted afterwards, nothing of the platform's own indices is touched).
 */
class EngineBenchmarkIT {

    static final String ES = System.getProperty("search.es.url", "http://localhost:9200");
    static final String INDEX = "nibras-bench-search-tmp";
    final HttpClient http = HttpClient.newHttpClient();
    final ObjectMapper mapper = new ObjectMapper();

    JsonNode call(String method, String path, String body) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(ES + path)).header("Content-Type", "application/json");
        HttpRequest r = (body == null ? b.method(method, HttpRequest.BodyPublishers.noBody()) : b.method(method, HttpRequest.BodyPublishers.ofString(body))).build();
        HttpResponse<String> resp = http.send(r, HttpResponse.BodyHandlers.ofString());
        return mapper.readTree(resp.body().isBlank() ? "{}" : resp.body());
    }

    @Test void postgresVersusElasticsearch() throws Exception {
        Assumptions.assumeTrue(Boolean.getBoolean("search.bench.es"), "set -Dsearch.bench.es=true to run the engine benchmark");
        try { call("GET", "/", null); } catch (Exception e) { Assumptions.abort("Elasticsearch is not reachable at " + ES); }
        SearchKit k = SearchKit.open();
        try {
            Map<String, UUID> ids = new LinkedHashMap<>();
            for (Doc d : SyntheticCorpus.docs()) ids.put(d.key(), k.add(d.key(), UUID.randomUUID(), d.caption(), "EMBEDDED", d.views(), d.likes(), d.comments(), d.shares(), d.saves(), d.ageDays()));
            call("DELETE", "/" + INDEX, null);
            call("PUT", "/" + INDEX, "{\"mappings\":{\"properties\":{\"ar\":{\"type\":\"text\",\"analyzer\":\"arabic\"},\"ckb\":{\"type\":\"text\",\"analyzer\":\"sorani\"},"
                    + "\"en\":{\"type\":\"text\",\"analyzer\":\"english\"},\"std\":{\"type\":\"text\",\"analyzer\":\"standard\"},\"key\":{\"type\":\"keyword\"}}}}");
            StringBuilder bulk = new StringBuilder();
            for (Doc d : SyntheticCorpus.docs()) {
                String text = mapper.writeValueAsString(d.caption());
                bulk.append("{\"index\":{\"_index\":\"").append(INDEX).append("\"}}\n").append("{\"ar\":").append(text).append(",\"ckb\":").append(text).append(",\"en\":").append(text).append(",\"std\":").append(text).append(",\"key\":\"").append(d.key()).append("\"}\n");
            }
            HttpResponse<String> br = http.send(HttpRequest.newBuilder(URI.create(ES + "/_bulk?refresh=true")).header("Content-Type", "application/x-ndjson").POST(HttpRequest.BodyPublishers.ofString(bulk.toString())).build(), HttpResponse.BodyHandlers.ofString());
            Assumptions.assumeTrue(!mapper.readTree(br.body()).path("errors").asBoolean(true), "bulk failed: " + br.body().substring(0, Math.min(300, br.body().length())));

            List<RelevanceMetrics.QueryRun> pg = new ArrayList<>(), es = new ArrayList<>();
            List<Long> pgMs = new ArrayList<>(), esMs = new ArrayList<>();
            for (int rep = 0; rep < 3; rep++) for (Q q : SyntheticCorpus.queries()) {
                Map<UUID, Integer> judged = new HashMap<>();
                q.grades().forEach((key, g) -> judged.put(ids.get(key), g));
                long t0 = System.nanoTime();
                List<UUID> p = pgOrder(k, q.text());
                pgMs.add((System.nanoTime() - t0) / 1_000_000);
                t0 = System.nanoTime();
                List<UUID> e = esOrder(q.text(), ids);
                esMs.add((System.nanoTime() - t0) / 1_000_000);
                if (rep == 0) { pg.add(new RelevanceMetrics.QueryRun(q.text(), q.lang(), q.intent(), p, judged)); es.add(new RelevanceMetrics.QueryRun(q.text(), q.lang(), q.intent(), e, judged)); }
            }
            call("DELETE", "/" + INDEX, null);
            List<RelevanceMetrics.QueryRun> pgSame = SearchEvaluationIT.sameLanguageOnly(pg), esSame = SearchEvaluationIT.sameLanguageOnly(es);
            Collections.sort(pgMs); Collections.sort(esMs);
            StringBuilder md = new StringBuilder("| Engine | Group | Queries | NDCG@10 | MRR | Recall@50 | Precision@5 | Zero-result |\n|---|---|---|---|---|---|---|---|\n");
            for (RelevanceMetrics.Summary s : RelevanceMetrics.report(pg)) md.append(String.format("| PostgreSQL FTS + trigram, app normalizer | %s | %d | %.3f | %.3f | %.3f | %.3f | %.3f |%n", s.group(), s.queries(), s.ndcg10(), s.mrr(), s.recall50(), s.precision5(), s.zeroResultRate()));
            for (RelevanceMetrics.Summary s : RelevanceMetrics.report(es)) md.append(String.format("| Elasticsearch 9 (arabic / sorani / english / standard analyzers, fuzziness AUTO) | %s | %d | %.3f | %.3f | %.3f | %.3f | %.3f |%n", s.group(), s.queries(), s.ndcg10(), s.mrr(), s.recall50(), s.precision5(), s.zeroResultRate()));
            md.append("\n**Same-language relevance only (grade ≥ 2; the cross-language \"related\" documents are dropped from the judgments)**\n\n| Engine | Queries | NDCG@10 | MRR | Recall@50 | Precision@5 | Zero-result |\n|---|---|---|---|---|---|---|\n");
            RelevanceMetrics.Summary ps = RelevanceMetrics.summarize("ALL", pgSame), esu = RelevanceMetrics.summarize("ALL", esSame);
            md.append(String.format("| PostgreSQL FTS + trigram (retrieval + lexical order only) | %d | %.3f | %.3f | %.3f | %.3f | %.3f |%n", ps.queries(), ps.ndcg10(), ps.mrr(), ps.recall50(), ps.precision5(), ps.zeroResultRate()));
            md.append(String.format("| Elasticsearch 9 | %d | %.3f | %.3f | %.3f | %.3f | %.3f |%n", esu.queries(), esu.ndcg10(), esu.mrr(), esu.recall50(), esu.precision5(), esu.zeroResultRate()));
            md.append(String.format("%nLatency per query on this machine: PostgreSQL p50 %d ms / p95 %d ms; Elasticsearch p50 %d ms / p95 %d ms (HTTP round trip included).%n",
                    pgMs.get(pgMs.size() / 2), pgMs.get((int) (pgMs.size() * 0.95)), esMs.get(esMs.size() / 2), esMs.get((int) (esMs.size() * 0.95))));
            System.out.println("\n=== ENGINE BENCHMARK ===\n" + md);
            String out = System.getProperty("search.bench.out");
            if (out != null && !out.isBlank()) Files.writeString(Path.of(out), md.toString());
        } finally { k.close(); }
    }

    /** The PG engine's own staged retrieval (strict AND → OR → fuzzy), ordered by its lexical rank — no ranking policy. */
    List<UUID> pgOrder(SearchKit k, String q) {
        QueryAnalyzer.Analysis a = QueryAnalyzer.analyze(q);
        Map<UUID, SearchEngine.Candidate> pool = new LinkedHashMap<>();
        SearchEngine.EngineQuery base = new SearchEngine.EngineQuery(SearchEngine.Stage.STRICT_AND, a.strictTokens(), a.stemTokens(), a.phrases(), a.excludes(), Set.of(), List.of(), Set.of(), Set.of(), null, null, null, 200);
        k.engine.searchCandidates(base).forEach(c -> pool.putIfAbsent(c.contentId(), c));
        if (pool.size() < 30 && !a.strictTokens().isEmpty()) {
            k.engine.searchCandidates(new SearchEngine.EngineQuery(SearchEngine.Stage.OR, a.strictTokens(), a.stemTokens(), a.phrases(), a.excludes(), Set.of(), List.of(), Set.of(), Set.of(), null, null, null, 200)).forEach(c -> pool.putIfAbsent(c.contentId(), c));
            List<String> fuzzy = new ArrayList<>();
            for (String t : a.strictTokens()) if (k.engine.documentFrequency(List.of(t)).getOrDefault(t, 0) == 0) fuzzy.addAll(k.engine.similarTerms(t, 3, 0.45));
            if (!fuzzy.isEmpty() && pool.size() < 3) k.engine.searchCandidates(new SearchEngine.EngineQuery(SearchEngine.Stage.FUZZY, a.strictTokens(), a.stemTokens(), a.phrases(), a.excludes(), Set.of(), fuzzy, Set.of(), Set.of(), null, null, null, 200)).forEach(c -> pool.putIfAbsent(c.contentId(), c));
        }
        List<SearchEngine.Candidate> l = new ArrayList<>(pool.values());
        l.sort(Comparator.comparingDouble((SearchEngine.Candidate c) -> Math.max(c.strictRank(), Math.max(c.looseRank() * 0.7, c.fuzzyRank() * 0.45))).reversed());
        List<UUID> out = new ArrayList<>();
        for (SearchEngine.Candidate c : l) out.add(c.contentId());
        return out;
    }

    List<UUID> esOrder(String q, Map<String, UUID> ids) throws Exception {
        String clean = q.replace("\"", "").replaceFirst("^#", "");
        String body = "{\"size\":50,\"query\":{\"multi_match\":{\"query\":" + mapper.writeValueAsString(clean) + ",\"fields\":[\"ar\",\"ckb\",\"en\",\"std\"],\"type\":\"most_fields\",\"fuzziness\":\"AUTO\"}}}";
        JsonNode r = call("POST", "/" + INDEX + "/_search", body);
        List<UUID> out = new ArrayList<>();
        for (JsonNode h : r.path("hits").path("hits")) { UUID id = ids.get(h.path("_source").path("key").asText()); if (id != null) out.add(id); }
        return out;
    }
}
