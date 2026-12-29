package ak.dev.nibras.app.search.text;

import java.util.List;

/**
 * Light, rule-based stemming for the LOOSE index only (spec §5.4: "add language-specific stemming only where it is measured to
 * help"). The benchmark in docs/search/SEARCH_EVALUATION.md measured it: without any stemming the PostgreSQL {@code simple}
 * configuration missed "الخبز" for "خبز", "goals" for "goal", Kurdish definite and plural suffixes — Elasticsearch's own language
 * analyzers found them. Stems are applied symmetrically (documents and queries) and only to the loose form, so a strict match
 * still outranks a stemmed one and tags / handles / names are never stemmed.
 *
 * <p>These are heuristics, deliberately conservative (minimum stem lengths) and NOT linguistically complete — native review of the
 * Arabic, Sorani and Kurmanji rules is needed before they are trusted.</p>
 */
public final class LightStemmer {

    private LightStemmer() { }

    private static final List<String> AR_PREFIX = List.of("وال", "بال", "کال", "فال", "لل", "ال");
    private static final List<String> AR_SUFFIX = List.of("ات", "ان", "ون", "ین", "ها");
    private static final List<String> CKB_SUFFIX = List.of("هکانی", "هکان", "هکه", "هکی", "کان", "یان", "ان");
    private static final List<String> KMR_SUFFIX = List.of("yen", "yan", "an", "en", "ya", "ye", "e", "a");

    /** @param token loose-folded token; @param lang ar | ckb | kmr | en | und */
    public static String stem(String token, String lang) {
        if (token == null || token.length() < 4) return token;
        boolean arabicScript = false;
        for (int i = 0; i < token.length(); ) { int cp = token.codePointAt(i); i += Character.charCount(cp); if (Character.UnicodeScript.of(cp) == Character.UnicodeScript.ARABIC) { arabicScript = true; break; } }
        return arabicScript ? stemArabicScript(token, lang) : stemLatin(token, lang);
    }

    private static String stemArabicScript(String t, String lang) {
        String s = t;
        for (String p : AR_PREFIX) if (s.startsWith(p) && s.length() - p.length() >= 3) { s = s.substring(p.length()); break; }
        for (String x : "ckb".equals(lang) ? CKB_SUFFIX : AR_SUFFIX) {
            if (s.endsWith(x) && s.length() - x.length() >= 3) { s = s.substring(0, s.length() - x.length()); break; }
        }
        return s;
    }

    private static String stemLatin(String t, String lang) {
        if ("kmr".equals(lang)) {
            if (t.length() < 6) return t;
            for (String x : KMR_SUFFIX) if (t.endsWith(x) && t.length() - x.length() >= 4) return t.substring(0, t.length() - x.length());
            return t;
        }
        // English (also the default for undetermined Latin text)
        if (t.endsWith("ies") && t.length() > 4) return t.substring(0, t.length() - 3) + "y";
        if (t.endsWith("ing") && t.length() > 5) return t.substring(0, t.length() - 3);
        if (t.endsWith("ed") && t.length() > 4) return t.substring(0, t.length() - 2);
        if (t.endsWith("es") && t.length() > 4 && (t.endsWith("ses") || t.endsWith("xes") || t.endsWith("zes") || t.endsWith("ches") || t.endsWith("shes"))) return t.substring(0, t.length() - 2);
        if (t.endsWith("s") && !t.endsWith("ss") && t.length() > 3) return t.substring(0, t.length() - 1);
        return t;
    }
}
