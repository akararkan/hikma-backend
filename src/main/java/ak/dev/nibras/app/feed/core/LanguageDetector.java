package ak.dev.nibras.app.feed.core;

/**
 * Lightweight per-text-block language and direction detection (§4.6). Nibras supports
 * Sorani Kurdish (Arabic script, RTL), Arabic (RTL), Kurmanji Kurdish (Latin, LTR) and
 * English (LTR). Direction is decided per block, so a Kurmanji comment under a Sorani
 * post is LTR inside an RTL layout.
 *
 * <p>Sorani is told apart from Arabic by letters that only Kurdish uses
 * (ڕ ڵ ۆ ێ ە ڤ ۊ پ چ ژ گ ک ی ۀ), Kurmanji from English by its diacritics
 * (ê î û ç ş) and a few very common function words.</p>
 */
public final class LanguageDetector {

    private LanguageDetector() { }

    public static final String SORANI = "ckb", ARABIC = "ar", KURMANJI = "kmr", ENGLISH = "en";

    public record Result(String language, String direction) {
        public boolean rtl() { return "rtl".equals(direction); }
    }

    public static Result detect(String text) {
        if (text == null || text.isBlank()) return new Result(null, "ltr");
        int arabicScript = 0, latin = 0, kurdishOnly = 0, kmrDiacritic = 0;
        for (int i = 0; i < text.length(); ) {
            int cp = text.codePointAt(i);
            i += Character.charCount(cp);
            if (cp >= 0x0600 && cp <= 0x06FF || cp >= 0x0750 && cp <= 0x077F || cp >= 0xFB50 && cp <= 0xFDFF
                    || cp >= 0xFE70 && cp <= 0xFEFF) {
                arabicScript++;
                if (cp == 0x0695 || cp == 0x06B5 || cp == 0x06C6 || cp == 0x06CE || cp == 0x06D5
                        || cp == 0x06A4 || cp == 0x06CA || cp == 0x067E || cp == 0x0686 || cp == 0x0698
                        || cp == 0x06AF || cp == 0x06A9 || cp == 0x06CC || cp == 0x06BE || cp == 0x06C0) {
                    kurdishOnly++;
                }
            } else if (Character.isLetter(cp) && cp < 0x250) {
                latin++;
                if ("êîûçşÊÎÛÇŞ".indexOf(cp) >= 0) kmrDiacritic++;
            }
        }
        if (arabicScript >= latin && arabicScript > 0) {
            // ک / ی / گ / پ / چ / ژ also appear in Persian and Urdu; the Sorani-only letters decide.
            boolean sorani = kurdishOnly >= 2 || (kurdishOnly >= 1 && arabicScript < 40);
            return new Result(sorani ? SORANI : ARABIC, "rtl");
        }
        if (latin == 0) return new Result(null, "ltr");
        String lower = text.toLowerCase();
        boolean kmr = kmrDiacritic > 0 || kmrCount(lower) >= 2;
        return new Result(kmr ? KURMANJI : ENGLISH, "ltr");
    }

    private static int kmrCount(String lower) {
        int n = 0;
        for (String w : new String[]{"û", "ji", "ez", "ew", "ev", "bi", "li", "ne", "ku", "çi", "heye", "tê", "dikim"}) {
            if (containsWord(lower, w)) n++;
        }
        return n;
    }

    private static boolean containsWord(String lower, String w) {
        int from = 0;
        while (true) {
            int at = lower.indexOf(w, from);
            if (at < 0) return false;
            boolean leftOk = at == 0 || !Character.isLetter(lower.charAt(at - 1));
            int end = at + w.length();
            boolean rightOk = end >= lower.length() || !Character.isLetter(lower.charAt(end));
            if (leftOk && rightOk) return true;
            from = at + 1;
        }
    }
}
