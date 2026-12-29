package ak.dev.nibras.app.search.text;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Extracts hashtags from caption text (spec §4.3). Unicode-aware — the legacy {@code #(\w+)} pattern is ASCII-only in
 * Java and silently dropped every Arabic, Sorani and Kurmanji (ç ş ê î û) tag. A tag is letters, marks, digits,
 * underscores and ZWNJ; it ends at whitespace or punctuation. The full-width and small hash signs that Arabic and
 * CJK keyboards produce are folded by NFKC before matching.
 */
public final class TagExtractor {

    private TagExtractor() { }

    /** Tags stored per item (spec default). */
    public static final int MAX_TAGS = 30;
    /** Tags 1–5 rank at full weight, 6–10 at half, the rest are stored and browsable but ignored for ranking. */
    public static final int FULL_WEIGHT_SLOTS = 5;
    public static final int HALF_WEIGHT_SLOTS = 10;

    private static final Pattern HASHTAG = Pattern.compile(
            "(?<![\\p{L}\\p{M}\\p{N}_&/])#([\\p{L}\\p{M}\\p{N}_\\u200C]{1,100})", Pattern.UNICODE_CASE);
    private static final Pattern MENTION = Pattern.compile(
            "(?<![\\p{L}\\p{M}\\p{N}_.])@([\\p{L}\\p{N}_.]{2,40})");

    public record ExtractedTag(String display, String canonical, String loose, int position) {
        public double slotWeight() { return TagExtractor.slotWeight(position); }
    }

    public static double slotWeight(int position) {
        if (position <= FULL_WEIGHT_SLOTS) return 1.0;
        if (position <= HALF_WEIGHT_SLOTS) return 0.5;
        return 0.0;
    }

    /** Valid, de-duplicated (by canonical key) tags in the author's order, at most {@link #MAX_TAGS}. */
    public static List<ExtractedTag> extract(String text) {
        return extract(text, MAX_TAGS);
    }

    public static List<ExtractedTag> extract(String text, int max) {
        if (text == null || text.isBlank()) return List.of();
        String s = Normalizer.normalize(text, Normalizer.Form.NFKC);
        Map<String, ExtractedTag> seen = new LinkedHashMap<>();
        Matcher m = HASHTAG.matcher(s);
        while (m.find() && seen.size() < max) {
            TextNormalizer.TagKeys k = TextNormalizer.tagKeys(m.group(1));
            if (k == null || seen.containsKey(k.canonical())) continue;
            seen.put(k.canonical(), new ExtractedTag(k.display(), k.canonical(), k.loose(), seen.size() + 1));
        }
        return new ArrayList<>(seen.values());
    }

    /** {@code @handle} mentions, lower-case, de-duplicated. */
    public static List<String> mentions(String text) {
        if (text == null || text.isBlank()) return List.of();
        List<String> out = new ArrayList<>();
        Matcher m = MENTION.matcher(Normalizer.normalize(text, Normalizer.Form.NFKC));
        while (m.find()) {
            String h = m.group(1).toLowerCase(java.util.Locale.ROOT);
            if (!out.contains(h)) out.add(h);
        }
        return out;
    }

    /** The caption with its hashtags removed — the text layer proper. */
    public static String withoutTags(String text) {
        if (text == null) return "";
        return HASHTAG.matcher(Normalizer.normalize(text, Normalizer.Form.NFKC)).replaceAll(" ").replaceAll("\\s{2,}", " ").strip();
    }
}
