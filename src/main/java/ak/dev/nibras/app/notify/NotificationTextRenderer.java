package ak.dev.nibras.app.notify;

import java.util.EnumMap;
import java.util.List;
import java.util.Map;

/**
 * Builds the human sentence of a notification from KEYS + names + a count, never by concatenating ad-hoc strings
 * (brief §3.4, §6.6, §7.4): "Aryan liked your post", "Aryan and Dilan …", "Aryan, Dilan and 5 others …".
 * Languages: en, ar (six plural forms, dual/plural verb agreement), ckb (Sorani), kmr (Kurmanji).
 *
 * <p><b>All Arabic / Sorani / Kurmanji wording below is a DRAFT for native-speaker proofreading</b>
 * (listed in docs/notifications/LOCALE_STRINGS.md). Names are wrapped in Unicode bidi isolates so a Latin name inside
 * an Arabic sentence does not scramble the order.</p>
 */
public final class NotificationTextRenderer {

    private NotificationTextRenderer() {}

    private static final char FSI = '⁨', PDI = '⁩';

    /** Possessive noun phrases per resource type and language ("your post"); Arabic is glued to the preposition. */
    private static final Map<String, Map<String, String>> POSS = Map.of(
            "en",  Map.of("post", "your post", "comment", "your comment", "answer", "your answer", "research", "your research",
                          "reel", "your reel", "question", "your question", "story", "your story", "other", "your content"),
            "ar",  Map.of("post", "منشورك", "comment", "تعليقك", "answer", "إجابتك", "research", "بحثك",
                          "reel", "مقطعك", "question", "سؤالك", "story", "قصتك", "other", "محتواك"),
            "ckb", Map.of("post", "پۆستەکەت", "comment", "کۆمێنتەکەت", "answer", "وەڵامەکەت", "research", "توێژینەوەکەت",
                          "reel", "ڕیڵەکەت", "question", "پرسیارەکەت", "story", "ستۆرییەکەت", "other", "ناوەڕۆکەکەت"),
            "kmr", Map.of("post", "postê te", "comment", "şîroveya te", "answer", "bersiva te", "research", "lêkolîna te",
                          "reel", "reela te", "question", "pirsa te", "story", "çîroka te", "other", "naveroka te"));

    /** Sentence patterns: {a} = actors phrase, {p} = possessive noun phrase. Index 0 singular, 1 dual (ar), 2 plural. */
    private static final Map<NotificationCatalogue, Map<String, String[]>> PATTERNS = new EnumMap<>(NotificationCatalogue.class);

    private static void def(NotificationCatalogue t, String[] en, String[] ar, String[] ckb, String[] kmr) {
        PATTERNS.put(t, Map.of("en", en, "ar", ar, "ckb", ckb, "kmr", kmr));
    }
    private static String[] x(String s)                { return new String[]{s, s, s}; }
    private static String[] x(String a, String b)      { return new String[]{a, b, b}; }
    private static String[] x(String a, String b, String c) { return new String[]{a, b, c}; }

    static {
        def(NotificationCatalogue.SOCIAL_LIKE, x("{a} liked {p}"),
                x("{a} أعجب ب{p}", "{a} أعجبا ب{p}", "{a} أعجبوا ب{p}"),
                x("{a} {p}ی بەدڵ بوو", "{a} {p}یان بەدڵ بوو"), x("{a} ji {p} hez kir"));
        def(NotificationCatalogue.SOCIAL_COMMENT, x("{a} commented on {p}"),
                x("{a} علّق على {p}", "{a} علّقا على {p}", "{a} علّقوا على {p}"),
                x("{a} کۆمێنتی لەسەر {p} کرد", "{a} کۆمێنتیان لەسەر {p} کرد"), x("{a} li ser {p} şîrove kir"));
        def(NotificationCatalogue.SOCIAL_REPLY, x("{a} replied to {p}"),
                x("{a} ردّ على {p}", "{a} ردّا على {p}", "{a} ردّوا على {p}"),
                x("{a} وەڵامی {p}ی دایەوە", "{a} وەڵامی {p}یان دایەوە"), x("{a} bersiva {p} da"));
        def(NotificationCatalogue.SOCIAL_MENTION, x("{a} mentioned you"),
                x("{a} أشار إليك", "{a} أشارا إليك", "{a} أشاروا إليك"),
                x("{a} ئاماژەی پێ کردیت", "{a} ئاماژەیان پێ کردیت"), x("{a} behsa te kir"));
        def(NotificationCatalogue.SOCIAL_FOLLOW, x("{a} started following you"),
                x("{a} بدأ بمتابعتك", "{a} بدآ بمتابعتك", "{a} بدؤوا بمتابعتك"),
                x("{a} دەستی کرد بە شوێنکەوتنت", "{a} دەستیان کرد بە شوێنکەوتنت"), x("{a} dest bi şopandina te kir"));
        def(NotificationCatalogue.SOCIAL_FOLLOW_REQUEST, x("{a} asked to follow you"),
                x("{a} طلب متابعتك", "{a} طلبا متابعتك", "{a} طلبوا متابعتك"),
                x("{a} داوای شوێنکەوتنی کردووی", "{a} داوای شوێنکەوتنیان کردووی"), x("{a} daxwaza şopandina te kir"));
        def(NotificationCatalogue.SOCIAL_FOLLOW_ACCEPTED, x("{a} accepted your follow request"),
                x("{a} قبل طلب متابعتك", "{a} قبلا طلب متابعتك", "{a} قبلوا طلب متابعتك"),
                x("{a} داواکارییەکەی شوێنکەوتنی تۆی قبوڵ کرد", "{a} داواکارییەکەی شوێنکەوتنی تۆیان قبوڵ کرد"),
                x("{a} daxwaza şopandina te pejirand"));
        def(NotificationCatalogue.STORY_REACTION, x("{a} reacted to {p}"),
                x("{a} تفاعل مع {p}", "{a} تفاعلا مع {p}", "{a} تفاعلوا مع {p}"),
                x("{a} کاردانەوەی بۆ {p} هەبوو", "{a} کاردانەوەیان بۆ {p} هەبوو"), x("{a} bersiv da {p}"));
        def(NotificationCatalogue.SHARE_RECEIVED, x("{a} sent you something"),
                x("{a} أرسل إليك محتوى", "{a} أرسلا إليك محتوى", "{a} أرسلوا إليك محتوى"),
                x("{a} شتێکی بۆ ناردیت", "{a} شتێکیان بۆ ناردیت"), x("{a} tiştek ji te re şand"));
        def(NotificationCatalogue.CONTENT_PUBLISHED, x("{p} is now live"), x("تم نشر {p}"),
                x("{p} بڵاوکرایەوە"), x("{p} hat weşandin"));
        def(NotificationCatalogue.CONTENT_REVIEW, x("{p} is under review"), x("{p} قيد المراجعة"),
                x("{p} لە پێداچوونەوەدایە"), x("{p} di bin nirxandinê de ye"));
        def(NotificationCatalogue.SECURITY_LOGIN, x("New sign-in to your account"), x("تسجيل دخول جديد إلى حسابك"),
                x("چوونەژوورەوەیەکی نوێ بۆ هەژمارەکەت"), x("Têketineke nû ji bo hesabê te"));
    }

    private static final Map<String, String> AND = Map.of("en", "and", "ar", "و", "ckb", "و", "kmr", "û");
    private static final Map<String, String> COMMA = Map.of("en", ", ", "ar", "، ", "ckb", "، ", "kmr", ", ");
    private static final Map<String, String> SOMEONE = Map.of("en", "Someone", "ar", "شخص ما", "ckb", "کەسێک", "kmr", "Kesek");

    private static final Map<String, String> GENERIC = Map.of(
            "en", "You have a new notification", "ar", "لديك إشعار جديد",
            "ckb", "ئاگادارکردنەوەیەکی نوێت هەیە", "kmr", "Agahdariyeke te ya nû heye");
    private static final Map<String, String> GENERIC_MESSAGE = Map.of(
            "en", "New message", "ar", "رسالة جديدة", "ckb", "پەیامێکی نوێ", "kmr", "Peyamek nû");

    /** Lock-screen text when previews are off ("Never"): no names, no content (brief §3.5). */
    public static String generic(NotificationCatalogue type, String langTag) {
        String lang = PluralRules.lang(langTag);
        boolean chat = type == NotificationCatalogue.CHAT_MESSAGE || type == NotificationCatalogue.CHAT_GROUP_MESSAGE
                || type == NotificationCatalogue.CHAT_MENTION || type == NotificationCatalogue.CHAT_REQUEST;
        return (chat ? GENERIC_MESSAGE : GENERIC).get(lang);
    }

    /** Whether this type has a rendered sentence (otherwise callers keep the stored title/body). */
    public static boolean supports(NotificationCatalogue type) { return PATTERNS.containsKey(type); }

    /**
     * @param actorNames newest first; may hold fewer names than {@code actorCount} (aggregated rows keep ≤3)
     * @param actorCount total number of distinct actors the row stands for
     * @param resourceKind post|comment|answer|research|reel|question|story|other (null → other)
     * @return the sentence, or null when the type has no template
     */
    public static String render(NotificationCatalogue type, List<String> actorNames, long actorCount,
                                String resourceKind, String langTag) {
        Map<String, String[]> byLang = PATTERNS.get(type);
        if (byLang == null) return null;
        String lang = PluralRules.lang(langTag);
        String[] patterns = byLang.get(lang);
        long count = Math.max(actorCount, actorNames == null ? 0 : actorNames.size());
        int form = count <= 1 ? 0 : (count == 2 ? 1 : 2);
        String pattern = patterns[form];
        String noun = POSS.get(lang).getOrDefault(resourceKind == null ? "other" : resourceKind.toLowerCase(),
                POSS.get(lang).get("other"));
        return pattern.replace("{a}", actors(actorNames, count, lang)).replace("{p}", noun).strip();
    }

    /** "A" · "A and B" · "A, B and 5 others". Public for tests. */
    public static String actors(List<String> names, long count, String lang) {
        String and = AND.get(lang);
        if (names == null || names.isEmpty()) return SOMEONE.get(lang);
        String a = iso(names.get(0));
        if (count <= 1) return a;
        if (names.size() < 2) return a + " " + and + " " + others(count - 1, lang);     // only the latest actor is known
        String b = iso(names.get(1));
        if (count == 2) return a + " " + and + " " + b;
        return a + COMMA.get(lang) + b + " " + and + " " + others(count - 2, lang);
    }

    /** The plural-aware "N others" phrase. Public for tests. */
    public static String others(long n, String lang) {
        PluralRules.Category c = PluralRules.of(lang, n);
        return switch (lang) {
            case "ar" -> switch (c) {
                case ONE -> "شخص آخر";
                case TWO -> "شخصان آخران";
                case FEW -> n + " أشخاص آخرين";
                case MANY -> n + " شخصًا آخر";
                default -> n + " شخص آخر";
            };
            case "ckb" -> n + " کەسی تر";
            case "kmr" -> c == PluralRules.Category.ONE ? "1 kesek din" : n + " kesên din";
            default -> c == PluralRules.Category.ONE ? "1 other" : n + " others";
        };
    }

    private static String iso(String name) { return FSI + name + PDI; }
}
