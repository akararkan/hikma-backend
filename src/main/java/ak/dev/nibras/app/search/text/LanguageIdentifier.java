package ak.dev.nibras.app.search.text;

import java.util.List;
import java.util.Set;

/**
 * Language ID for captions and queries (spec §5.2 step 1): script rules first — Kurdish-specific letters and the Latin
 * Hawar characters are strong hints — then small function-word lists. No model, no dependency. The result is a score,
 * not a guarantee: very short texts return a low confidence, mixed-language text returns the top two.
 *
 * <p>Codes: {@code ar}, {@code ckb} (Sorani), {@code kmr} (Kurmanji), {@code en}, {@code und}.</p>
 */
public final class LanguageIdentifier {

    private LanguageIdentifier() { }

    public record Detection(String language, double confidence, String secondary, double secondaryConfidence,
                            String script) {
        public static final Detection UNKNOWN = new Detection("und", 0, null, 0, "NONE");
    }

    private static final Set<String> CKB_WORDS = norm("و", "لە", "بۆ", "ئەم", "ئەو", "کە", "دا", "نەک", "ئێمە", "ئێوە", "من", "تۆ",
            "هەموو", "زۆر", "باش", "چۆن", "چی", "ئایا", "لەگەڵ", "وەک", "بەڵام", "یان", "ئەمڕۆ", "دەکات", "دەبێت", "هەیە", "نییە");
    private static final Set<String> AR_WORDS = norm("في", "من", "على", "إلى", "الى", "هذا", "هذه", "التي", "الذي", "ما", "لا", "أن",
            "ان", "كان", "مع", "عن", "هل", "كيف", "لماذا", "ماذا", "أو", "او", "ثم", "كل", "بعد", "قبل", "هو", "هي", "نحن");
    private static final Set<String> KMR_WORDS = norm("û", "li", "ji", "bi", "ne", "ez", "tu", "em", "ev", "ku", "di", "ya", "yê", "yên",
            "ye", "e", "ber", "çi", "çawa", "çima", "kengî", "gelo", "jî", "lê", "an", "da", "ra", "wan", "wê", "me", "te");
    private static final Set<String> EN_WORDS = norm("the", "and", "of", "to", "is", "in", "for", "on", "with", "that", "this", "it", "as",
            "are", "was", "be", "by", "at", "how", "what", "why", "when", "where", "who", "from", "or", "an", "a", "you", "i", "we");

    private static Set<String> norm(String... words) {
        Set<String> out = new java.util.HashSet<>();
        for (String w : words) out.add(TextNormalizer.strict(w));
        return Set.copyOf(out);
    }

    /** Letters that exist in Sorani but not in Arabic. */
    private static boolean sorani(int cp) {
        return cp == 'ڕ' || cp == 'ڵ' || cp == 'ێ' || cp == 'ۆ' || cp == 'ە' || cp == 'ڤ';
    }
    /** Letters Persian / Kurdish add to Arabic (shared by Sorani, so weaker evidence). */
    private static boolean persianExtra(int cp) {
        return cp == 'پ' || cp == 'چ' || cp == 'ژ' || cp == 'گ' || cp == 'ک' || cp == 'ی';
    }

    public static Detection detect(String text) {
        if (text == null || text.isBlank()) return Detection.UNKNOWN;
        int arabic = 0, latin = 0, soraniLetters = 0, persian = 0, hawar = 0, letters = 0;
        for (int i = 0; i < text.length(); ) {
            int cp = text.codePointAt(i);
            i += Character.charCount(cp);
            if (!Character.isLetter(cp)) continue;
            letters++;
            Character.UnicodeScript sc = Character.UnicodeScript.of(cp);
            if (sc == Character.UnicodeScript.ARABIC) {
                arabic++;
                if (sorani(cp)) soraniLetters++;
                else if (persianExtra(cp)) persian++;
            } else if (sc == Character.UnicodeScript.LATIN) {
                latin++;
                if ("çşêîûÇŞÊÎÛ".indexOf(cp) >= 0) hawar++;
            }
        }
        if (letters == 0) return Detection.UNKNOWN;

        List<String> toks = TextNormalizer.strictTokens(text);
        double ckbScore = 0, arScore = 0, kmrScore = 0, enScore = 0;
        for (String t : toks) {
            if (CKB_WORDS.contains(t)) ckbScore += 1.0;
            if (AR_WORDS.contains(t)) arScore += 1.0;
            if (KMR_WORDS.contains(t)) kmrScore += 1.0;
            if (EN_WORDS.contains(t)) enScore += 1.0;
        }
        double n = Math.max(1, toks.size());
        double arabicShare = (double) arabic / letters, latinShare = (double) latin / letters;
        String script = arabicShare >= 0.5 ? "ARABIC" : latinShare >= 0.5 ? "LATIN" : "MIXED";

        // base score by script, then evidence
        ckbScore = arabicShare * (0.30 + 2.2 * soraniLetters / Math.max(1, arabic) * 4 + 0.25 * persian / Math.max(1, arabic)) + 0.9 * ckbScore / n;
        arScore = arabicShare * (0.55 - 3.0 * soraniLetters / Math.max(1, arabic) - 0.4 * persian / Math.max(1, arabic)) + 0.9 * arScore / n;
        kmrScore = latinShare * (0.20 + 5.0 * hawar / Math.max(1, latin)) + 1.1 * kmrScore / n - 0.8 * enScore / n;
        enScore = latinShare * (0.45 - 4.0 * hawar / Math.max(1, latin)) + 1.1 * enScore / n - 0.5 * kmrScore / n;

        String[] names = {"ar", "ckb", "kmr", "en"};
        double[] sc = {arScore, ckbScore, kmrScore, enScore};
        int best = 0, second = -1;
        for (int i = 1; i < 4; i++) if (sc[i] > sc[best]) best = i;
        for (int i = 0; i < 4; i++) if (i != best && (second < 0 || sc[i] > sc[second])) second = i;
        double total = 0;
        for (double v : sc) total += Math.max(0, v);
        if (total <= 0.0001 || sc[best] <= 0) return new Detection("und", 0, null, 0, script);
        double conf = Math.max(0, sc[best]) / total;
        // very short text carries little evidence
        double evidence = Math.min(1.0, letters / 12.0);
        conf = Math.min(0.99, conf * (0.5 + 0.5 * evidence));
        double c2 = sc[second] > 0 ? Math.min(0.99, sc[second] / total * (0.5 + 0.5 * evidence)) : 0;
        return new Detection(names[best], round(conf), c2 > 0.25 ? names[second] : null, round(c2), script);
    }

    private static double round(double v) { return Math.round(v * 1000.0) / 1000.0; }
}
