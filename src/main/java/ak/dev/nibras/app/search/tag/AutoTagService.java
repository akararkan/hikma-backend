package ak.dev.nibras.app.search.tag;

import ak.dev.nibras.app.search.text.TagExtractor;
import ak.dev.nibras.app.search.text.TextNormalizer;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.*;

/**
 * Auto-tag suggestions for the composer (spec §4.1 AUTO, §4.7): the draft caption's words and word-pairs are matched against the
 * tag vocabulary (strict, alias and loose) and ranked by specificity. They are SUGGESTIONS with a confidence — never forced; the
 * author taps a chip, which inserts the hashtag into the caption (so it is stored as an ordinary author tag).
 *
 * <p>The media layers (OCR / speech) join in once enrichment has produced text for the media id; until then, and for languages
 * where OCR / ASR did not pass their quality gate, suggestions come from the caption alone.</p>
 */
@Service
public class AutoTagService {

    public record AutoTag(String key, String displayName, double confidence, String basis, long postCount) { }

    private final NamedParameterJdbcTemplate jdbc;
    private final TagService tags;

    public AutoTagService(NamedParameterJdbcTemplate jdbc, TagService tags) { this.jdbc = jdbc; this.tags = tags; }

    public List<AutoTag> suggest(String caption, String extraText, int limit) {
        Set<String> already = new HashSet<>();
        for (TagExtractor.ExtractedTag t : TagExtractor.extract(caption)) already.add(t.canonical());
        List<String> words = TextNormalizer.strictTokens(TagExtractor.withoutTags(caption) + " " + (extraText == null ? "" : extraText));
        if (words.isEmpty()) return List.of();

        Map<String, String> candidates = new LinkedHashMap<>();       // candidate key → basis
        for (int n = 1; n <= 3; n++) {
            for (int i = 0; i + n <= words.size(); i++) {
                List<String> gram = words.subList(i, i + n);
                if (n == 1 && gram.get(0).length() < 3) continue;
                candidates.putIfAbsent(String.join("_", gram), n == 1 ? "word" : "phrase");
            }
            if (candidates.size() > 400) break;
        }
        Set<String> loose = new HashSet<>();
        for (String c : candidates.keySet()) loose.add(TextNormalizer.looseOfStrict(c).replace("_", ""));
        List<Map<String, Object>> rows = new ArrayList<>(jdbc.queryForList("SELECT id, canonical_key, loose_key, display_name FROM tags WHERE status = 'ACTIVE' AND merged_into IS NULL "
                + "AND (canonical_key IN (:k) OR loose_key IN (:l)) LIMIT 100", Map.of("k", candidates.keySet(), "l", loose)));
        rows.addAll(jdbc.queryForList("SELECT t.id, t.canonical_key, t.loose_key, t.display_name FROM tag_aliases a JOIN tags t ON t.id = a.tag_id WHERE a.approved = true "
                + "AND t.status = 'ACTIVE' AND t.merged_into IS NULL AND a.alias_key IN (:k) LIMIT 50", Map.of("k", candidates.keySet())));
        Map<Long, Long> counts = tags.postCounts(rows.stream().map(r -> ((Number) r.get("id")).longValue()).distinct().toList());
        List<AutoTag> out = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (Map<String, Object> r : rows) {
            String key = (String) r.get("canonical_key");
            if (already.contains(key) || !seen.add(key)) continue;
            long c = counts.getOrDefault(((Number) r.get("id")).longValue(), 0L);
            String basis = candidates.getOrDefault(key, candidates.getOrDefault(TextNormalizer.looseOfStrict(key), "word"));
            // phrases that matched a multi-word tag are stronger evidence than a lone common word
            double conf = Math.min(0.99, ("phrase".equals(basis) ? 0.75 : 0.55) + 0.1 * Math.min(1.0, Math.log1p(c) / 6.0));
            out.add(new AutoTag(key, (String) r.get("display_name"), Math.round(conf * 1000) / 1000.0, basis, c));
        }
        out.sort(Comparator.comparingDouble(AutoTag::confidence).reversed().thenComparingLong(AutoTag::postCount).reversed());
        return out.size() > limit ? out.subList(0, limit) : out;
    }
}
