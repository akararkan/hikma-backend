package ak.dev.nibras.app.search;

import ak.dev.nibras.app.search.index.SearchEngine;
import ak.dev.nibras.app.search.api.SearchService;
import ak.dev.nibras.app.search.text.TextNormalizer;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.*;

/**
 * Engine and pipeline latency at scale on THIS machine (PostgreSQL real; Cassandra and Redis mocked, so the gate and hydration cost
 * of a real deployment is NOT included). Off by default; run with {@code -Dsearch.scale=20000}. Everything is rolled back.
 * The documents are generated random word salads from a synthetic vocabulary in four scripts — they measure index and query
 * cost, not relevance.
 */
class SearchScaleIT {

    @Test void latencyAtScale() {
        int n = Integer.getInteger("search.scale", 0);
        Assumptions.assumeTrue(n > 0, "set -Dsearch.scale=<documents> to run the scale measurement");
        SearchKit k = SearchKit.open();
        try {
            Random rnd = new Random(7);
            String[] syl = {"ba", "ka", "ra", "lo", "mi", "sa", "ne", "tu", "zi", "do", "çi", "şe", "ya", "ve", "ho", "pa"};
            String[] ar = {"كتاب", "مدينة", "طريق", "جبل", "نهر", "بحر", "شمس", "قمر", "حديقة", "مدرسة", "سوق", "بيت", "ماء", "خبز", "شجرة", "نجم"};
            String[] ckb = {"کتێب", "شار", "ڕێگا", "چیا", "ڕووبار", "دەریا", "هەتاو", "مانگ", "باخ", "قوتابخانە", "بازاڕ", "ماڵ", "ئاو", "نان", "دار", "ئەستێرە"};
            List<String> vocab = new ArrayList<>();
            for (int i = 0; i < 3000; i++) vocab.add(syl[rnd.nextInt(16)] + syl[rnd.nextInt(16)] + syl[rnd.nextInt(16)]);
            Collections.addAll(vocab, ar); Collections.addAll(vocab, ckb);
            long t0 = System.nanoTime();
            for (int i = 0; i < n; i++) {
                StringBuilder cap = new StringBuilder();
                for (int w = 0; w < 6 + rnd.nextInt(8); w++) cap.append(vocab.get((int) Math.min(vocab.size() - 1, Math.abs(rnd.nextGaussian() * vocab.size() / 4)))).append(' ');
                String caption = cap.toString().trim();
                String tags = TextNormalizer.strict("#" + vocab.get(rnd.nextInt(60)));
                UUID id = UUID.randomUUID();
                k.engine.upsert(new SearchEngine.IndexDocument("POST", id, UUID.randomUUID(), 1, "TEXT", "en", 0.8, caption, tags, "", "", "", "",
                        TextNormalizer.strict(tags), TextNormalizer.loose(tags), TextNormalizer.strict(caption), TextNormalizer.loose(caption), "", "", "", "",
                        "PUBLIC", Instant.now().minusSeconds(rnd.nextInt(86400 * 60)), null, null, 0.6, 0, "", null, Map.of()));
            }
            k.jdbc.getJdbcTemplate().execute("ANALYZE search_documents");
            long indexMs = (System.nanoTime() - t0) / 1_000_000;
            List<Long> engineMs = new ArrayList<>();
            for (int i = 0; i < 300; i++) {
                String q = vocab.get((int) Math.abs(rnd.nextGaussian() * 500) % vocab.size()) + (rnd.nextBoolean() ? " " + vocab.get(rnd.nextInt(200)) : "");
                long s = System.nanoTime();
                k.engine.searchCandidates(new SearchEngine.EngineQuery(SearchEngine.Stage.STRICT_AND, TextNormalizer.strictTokens(q), TextNormalizer.looseTokens(q), List.of(), List.of(), Set.of(), List.of(), Set.of(), Set.of(), null, null, null, 400));
                engineMs.add((System.nanoTime() - s) / 1_000_000);
            }
            Collections.sort(engineMs);
            System.out.printf("%n=== SCALE %d documents: indexed in %d ms (%.0f docs/s); engine candidate query p50 %d ms, p95 %d ms, p99 %d ms ===%n", n, indexMs, n * 1000.0 / indexMs,
                    engineMs.get(engineMs.size() / 2), engineMs.get((int) (engineMs.size() * 0.95)), engineMs.get((int) (engineMs.size() * 0.99)));
        } finally { k.close(); }
    }
}
