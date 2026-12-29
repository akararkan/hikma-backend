package ak.dev.nibras.app.notify;

/** CLDR plural categories for the four app languages (Arabic has six). Pure, no dependencies. */
public final class PluralRules {

    private PluralRules() {}

    public enum Category { ZERO, ONE, TWO, FEW, MANY, OTHER }

    public static Category of(String lang, long n) {
        long a = Math.abs(n);
        if ("ar".equals(lang)) {
            if (a == 0) return Category.ZERO;
            if (a == 1) return Category.ONE;
            if (a == 2) return Category.TWO;
            long m100 = a % 100;
            if (m100 >= 3 && m100 <= 10) return Category.FEW;
            if (m100 >= 11) return Category.MANY;
            return Category.OTHER;
        }
        // en, ckb (Sorani), kmr (Kurmanji): one / other
        return a == 1 ? Category.ONE : Category.OTHER;
    }

    /** Normalise a locale tag ("ar-IQ", "ku-Latn", "ckb", "en_US") to one of en|ar|ckb|kmr. Unknown → en. */
    public static String lang(String tag) {
        if (tag == null || tag.isBlank()) return "en";
        String t = tag.trim().toLowerCase().replace('_', '-');
        if (t.startsWith("ar")) return "ar";
        if (t.startsWith("ckb") || t.equals("ku-arab") || t.startsWith("ku-iq")) return "ckb";   // same split as ErrorLanguage
        if (t.startsWith("kmr") || t.startsWith("ku")) return "kmr";                          // bare "ku" and ku-Latn = Kurmanji
        return "en";
    }
}
