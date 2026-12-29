package ak.dev.nibras.app.search.rank;

import ak.dev.nibras.app.search.text.TextNormalizer;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;

/**
 * Anti-stuffing and quality scoring computed at index time (spec §7.3, §7.4). Pure.
 *
 * <p>The result is a bounded spam score in [0, 1] with machine-readable reason codes — never a silent demotion: every
 * penalty is explainable, reviewable and appealable, and severe cases belong to moderation, not to this scorer.
 * Tags that do not fit the item's own text layers are reported so the ranker can ignore them.</p>
 */
public final class SpamScorer {

    private SpamScorer() { }

    public record Input(String caption, List<TagIn> tags, String ocr, String asr, String alt, String place,
                        int copiedByOtherAuthors, int sameAuthorDuplicates, double languageConfidence, boolean hasMedia) { }

    /** A tag on the item: canonical key words and its 1-based slot. */
    public record TagIn(String canonical, String loose, int position) { }

    public record Result(double spam, List<String> reasons, Set<String> unfitTagKeys, double quality, String dupKey) { }

    public static Result score(Input in) {
        List<String> captionTokens = TextNormalizer.strictTokens(in.caption());
        Set<String> layer = new HashSet<>(captionTokens);
        for (String f : new String[]{in.ocr(), in.asr(), in.alt(), in.place()}) layer.addAll(TextNormalizer.strictTokens(f));
        Set<String> layerLoose = new HashSet<>();
        for (String t : layer) layerLoose.add(TextNormalizer.looseOfStrict(t));

        List<String> reasons = new ArrayList<>();
        double spam = 0;
        int n = in.tags().size();

        // 1) too many tags
        if (n > 15) { spam += Math.min(0.25, 0.25 * (n - 15) / 15.0); reasons.add("TAG_STUFFING"); }

        // 2) tags that do not fit the content (needs a text layer to compare with; a tag-only reel is not penalised)
        Set<String> unfit = new LinkedHashSet<>();
        int considered = 0;
        int layerTokenCount = captionTokens.size() + TextNormalizer.strictTokens(in.ocr()).size() + TextNormalizer.strictTokens(in.asr()).size()
                + TextNormalizer.strictTokens(in.alt()).size() + TextNormalizer.strictTokens(in.place()).size();
        if (layerTokenCount >= 2) {       // enough text to compare the tags with (repeats count: a one-word caption stuffed with unrelated tags is still stuffing)
            for (TagIn t : in.tags()) {
                if (t.position() > 10) continue;
                considered++;
                if (!fits(t, layer, layerLoose)) unfit.add(t.canonical());
            }
            if (considered >= 4 && unfit.size() > considered / 2) {
                spam += 0.30 * unfit.size() / considered;
                reasons.add("TAG_TEXT_MISMATCH");
            } else {
                // a handful of tags that the caption does not repeat is normal (a caption about trees, tagged #olive): the author is
                // trusted, and nothing is ignored. Only an item that looks stuffed has its unrelated tags discounted.
                unfit.clear();
            }
        }

        // 3) repeated keywords in the caption
        Map<String, Integer> freq = new HashMap<>();
        for (String t : captionTokens) if (t.length() >= 3) freq.merge(t, 1, Integer::sum);
        int maxFreq = freq.values().stream().max(Integer::compare).orElse(0);
        if (maxFreq > 4) { spam += Math.min(0.25, 0.05 * (maxFreq - 4)); reasons.add("KEYWORD_REPEAT"); }

        // 4) tags dwarf the text
        if (n > 8 && n > 1.5 * Math.max(1, captionTokens.size())) { spam += 0.15; reasons.add("HIGH_TAG_RATIO"); }

        // 5) copied captions
        if (in.copiedByOtherAuthors() >= 3) { spam += Math.min(0.40, 0.25 + 0.03 * (in.copiedByOtherAuthors() - 3)); reasons.add("COPIED_CAPTION"); }
        if (in.sameAuthorDuplicates() >= 3) { spam += 0.15; reasons.add("REPEATED_POSTING"); }

        spam = Math.max(0, Math.min(1, spam));

        // quality: completeness, language clarity, a sensible number of tags, media present
        double q = 0.25;
        if (captionTokens.size() >= 3) q += 0.25;
        if (in.hasMedia()) q += 0.20;
        if (n >= 1 && n <= 8) q += 0.15;
        q += 0.15 * Math.min(1.0, in.languageConfidence());
        q = Math.max(0, Math.min(1, q - 0.5 * spam));

        return new Result(Math.round(spam * 10000) / 10000.0, List.copyOf(reasons), unfit, Math.round(q * 10000) / 10000.0, dupKey(captionTokens));
    }

    private static boolean fits(TagIn t, Set<String> layer, Set<String> layerLoose) {
        for (String w : t.canonical().split("_")) {
            if (w.isEmpty()) continue;
            if (layer.contains(w) || layerLoose.contains(TextNormalizer.looseOfStrict(w))) return true;
            // the tag may be a prefix / stem of a word in the text, or the reverse (min length keeps it honest)
            if (w.length() >= 4) {
                for (String l : layer) if (l.length() >= 4 && (l.startsWith(w) || w.startsWith(l))) return true;
            }
        }
        // a joined multi-word tag ("iftartime") against adjacent caption words
        String joined = t.canonical().replace("_", "");
        return joined.length() >= 4 && layer.stream().anyMatch(l -> l.length() >= 4 && joined.contains(l));
    }

    /** Stable fingerprint of a caption's content words — equal for copied captions regardless of case, diacritics or order. */
    public static String dupKey(List<String> strictTokens) {
        Set<String> uniq = new TreeSet<>();
        for (String t : strictTokens) if (t.length() >= 2) uniq.add(TextNormalizer.looseOfStrict(t));
        if (uniq.size() < 4) return null;
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-1");
            byte[] h = md.digest(String.join(" ", uniq).getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < 10; i++) sb.append(String.format("%02x", h[i]));
            return sb.toString();
        } catch (Exception e) { return null; }
    }
}
