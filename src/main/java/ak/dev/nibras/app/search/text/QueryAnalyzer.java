package ak.dev.nibras.app.search.text;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Turns a raw query into an analysis (spec §6): normalized forms, language / script, operators, an initial intent,
 * stripped question words, stop-word removal and time-sensitivity. Pure — database-dependent stages (exact tag /
 * handle match, alias expansion, spelling, spiking tags) are applied afterwards by the search service, which may only
 * <em>refine</em> the intent. Intent changes composition and weights, never visibility.
 */
public final class QueryAnalyzer {

    private QueryAnalyzer() { }

    public static final int MAX_QUERY_LENGTH = 100;

    public enum Intent { TAG, PERSON, PLACE, TOPIC, QUESTION, NAVIGATIONAL }

    public record Analysis(
            String raw,
            String strict,                    // whole query, strict-normalized
            String loose,
            List<String> strictTokens,        // content tokens (stop words and question words removed; phrases kept whole)
            List<String> looseTokens,
            List<String> stemTokens,          // loose + light stemming, for the loose index (documents are stemmed the same way)
            List<String> allStrictTokens,     // every token, nothing removed
            List<String> tagOperands,         // from #tag
            List<String> mentionOperands,     // from @name
            List<String> phrases,             // from "quoted phrase" (strict-normalized)
            List<String> excludes,            // from -word (strict-normalized)
            String language, double languageConfidence, String script,
            Intent intent,
            boolean question,
            boolean timeSensitive) {

        public boolean empty() { return strictTokens.isEmpty() && tagOperands.isEmpty() && mentionOperands.isEmpty() && phrases.isEmpty(); }
    }

    private static final Pattern QUOTED = Pattern.compile("\"([^\"]{1,100})\"");
    private static final Pattern EXCLUDE = Pattern.compile("(?<![\\p{L}\\p{N}])-([\\p{L}\\p{M}\\p{N}_]{2,40})");
    private static final Pattern TAG_OP = Pattern.compile("[#＃﹟]([\\p{L}\\p{M}\\p{N}_\\u200C]{1,64})");
    private static final Pattern MENTION_OP = Pattern.compile("@([\\p{L}\\p{N}_.]{2,40})");

    private static final Set<String> STOP_EN = norm("the", "a", "an", "of", "to", "in", "on", "and", "or", "is", "are", "for", "with", "about");
    private static final Set<String> STOP_AR = norm("في", "من", "على", "الى", "عن", "مع", "هذا", "هذه", "و", "او", "ان", "ما", "التي", "الذي");
    private static final Set<String> STOP_CKB = norm("و", "لە", "بۆ", "کە", "دا", "یان", "لەگەڵ", "ئەم", "ئەو", "وەک");
    private static final Set<String> STOP_KMR = norm("û", "li", "ji", "bi", "di", "ku", "ya", "yê", "yên", "an", "da", "ra");

    /** Question words, per language, in strict-normalized form (leading position only). */
    private static final Set<String> Q_EN = norm("how", "what", "why", "when", "where", "who", "which", "can", "does", "is", "are");
    private static final Set<String> Q_AR = norm("كيف", "ما", "ماذا", "لماذا", "متى", "اين", "أين", "هل", "من", "ماهي", "ماهو");
    private static final Set<String> Q_CKB = norm("چۆن", "چی", "بۆچی", "کەی", "کوێ", "ئایا", "کێ", "چەند");
    private static final Set<String> Q_KMR = norm("çawa", "çi", "çima", "kengî", "li", "gelo", "kî", "kîjan", "çend");

    /** Words that are questions in one language and ordinary words in another ('li' = at, 'is', 'can', 'من' = from). */
    private static final Set<String> AMBIGUOUS_Q = Set.of("li", "is", "are", "can", "من", "does");

    private static final Set<String> TIME_WORDS = norm("today", "now", "latest", "breaking", "live", "tonight", "yesterday", "news", "new",
            "اليوم", "الان", "الآن", "عاجل", "مباشر", "اخر", "جديد", "الليلة",
            "ئەمڕۆ", "ئێستا", "نوێ", "ڕاستەوخۆ", "دوایین", "ئەمشەو",
            "îro", "niha", "nû", "rasterast", "dawî", "îşev", "nûçe");

    /** Word lists are written naturally; they are compared with strict-normalized tokens, so normalize them the same way. */
    private static Set<String> norm(String... words) {
        Set<String> out = new java.util.HashSet<>();
        for (String w : words) out.add(TextNormalizer.strict(w));
        return Set.copyOf(out);
    }

    public static Analysis analyze(String rawIn) {
        String raw = rawIn == null ? "" : rawIn.strip();
        if (raw.length() > MAX_QUERY_LENGTH) raw = raw.substring(0, MAX_QUERY_LENGTH);
        raw = raw.replaceAll("\\p{Cntrl}", " ");

        String work = java.text.Normalizer.normalize(raw, java.text.Normalizer.Form.NFKC);
        List<String> phrases = new ArrayList<>();
        Matcher q = QUOTED.matcher(work);
        while (q.find()) {
            String p = TextNormalizer.strict(q.group(1));
            if (!p.isEmpty()) phrases.add(p);
        }
        work = q.replaceAll(" ");

        List<String> excludes = new ArrayList<>();
        Matcher ex = EXCLUDE.matcher(work);
        while (ex.find()) {
            String t = TextNormalizer.strict(ex.group(1));
            if (!t.isEmpty()) excludes.add(t);
        }
        work = ex.replaceAll(" ");

        List<String> tags = new ArrayList<>();
        Matcher tm = TAG_OP.matcher(work);
        while (tm.find()) {
            TextNormalizer.TagKeys k = TextNormalizer.tagKeys(tm.group(1));
            if (k != null && !tags.contains(k.canonical())) tags.add(k.canonical());
        }
        work = tm.replaceAll(" ");

        List<String> mentions = new ArrayList<>();
        Matcher mm = MENTION_OP.matcher(work);
        while (mm.find()) {
            String h = mm.group(1).toLowerCase(java.util.Locale.ROOT);
            if (!mentions.contains(h)) mentions.add(h);
        }
        work = mm.replaceAll(" ");

        String strict = TextNormalizer.strict(work);
        List<String> all = TextNormalizer.strictTokens(work);

        LanguageIdentifier.Detection lang = LanguageIdentifier.detect(raw);
        String l = lang.language();

        // question detection: a leading question word in the query's language
        boolean question = !all.isEmpty() && isQuestionWord(all.get(0), l) && all.size() >= 2;
        if (raw.endsWith("?") || raw.endsWith("؟")) question = question || all.size() >= 3;

        List<String> content = new ArrayList<>();
        for (int i = 0; i < all.size(); i++) {
            String t = all.get(i);
            if (question && i == 0) continue;                                   // strip "how to", "كيف" …
            if (all.size() > 1 && isStop(t, l)) continue;                       // keep a lone stop word: it may be the query
            content.add(t);
        }
        if (content.isEmpty()) content.addAll(all);
        List<String> looseContent = new ArrayList<>(), stemContent = new ArrayList<>();
        for (String t : content) { looseContent.add(TextNormalizer.looseOfStrict(t)); stemContent.add(TextNormalizer.looseStemOfStrict(t, l)); }

        boolean time = false;
        for (String t : all) if (TIME_WORDS.contains(t)) { time = true; break; }

        Intent intent;
        if (!tags.isEmpty() && content.isEmpty() && mentions.isEmpty()) intent = Intent.TAG;
        else if (!mentions.isEmpty() && content.isEmpty() && tags.isEmpty()) intent = Intent.PERSON;
        else if (question) intent = Intent.QUESTION;
        else intent = Intent.TOPIC;

        return new Analysis(raw, strict, TextNormalizer.loose(work), List.copyOf(content), List.copyOf(looseContent), List.copyOf(stemContent), List.copyOf(all),
                List.copyOf(tags), List.copyOf(mentions), List.copyOf(phrases), List.copyOf(new LinkedHashSet<>(excludes)),
                l, lang.confidence(), lang.script(), intent, question, time);
    }

    private static boolean isQuestionWord(String t, String lang) {
        return switch (lang) {
            case "ar" -> Q_AR.contains(t);
            case "ckb" -> Q_CKB.contains(t);
            case "kmr" -> Q_KMR.contains(t);
            case "en" -> Q_EN.contains(t);
            default -> false;
        } || (!AMBIGUOUS_Q.contains(t) && (Q_EN.contains(t) || Q_AR.contains(t) || Q_CKB.contains(t) || Q_KMR.contains(t)));
    }

    private static boolean isStop(String t, String lang) {
        return switch (lang) {
            case "ar" -> STOP_AR.contains(t);
            case "ckb" -> STOP_CKB.contains(t);
            case "kmr" -> STOP_KMR.contains(t);
            case "en" -> STOP_EN.contains(t);
            default -> STOP_EN.contains(t) || STOP_AR.contains(t) || STOP_CKB.contains(t) || STOP_KMR.contains(t);
        };
    }
}
