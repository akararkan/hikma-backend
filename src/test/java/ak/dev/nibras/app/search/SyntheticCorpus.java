package ak.dev.nibras.app.search;

import java.util.*;

/**
 * A SYNTHETIC, neutral test corpus in Arabic (ar), Central Kurdish / Sorani (ckb), Kurmanji (kmr) and English (en): ten everyday
 * topics (baking, hiking, poetry and books, football, olive growing, a citadel's history, folk music, rice dolma, chess,
 * photography), one post per topic per language, plus distractors that share ordinary words with the topics, and a few spam /
 * viral items. Written by the engineers, NOT by native-speaker judges — every Arabic, Sorani and Kurmanji string and every
 * relevance judgment here needs native review before the numbers mean anything. It exists to exercise the machinery and to give
 * the ablations something to move, not to certify quality.
 */
public final class SyntheticCorpus {

    private SyntheticCorpus() { }

    public record Doc(String key, String topic, String lang, String caption, long views, long likes, long comments, long shares, long saves, int ageDays) { }

    /** A judged query: relevant docs by key with grades; everything else is 0. */
    public record Q(String text, String lang, String intent, Map<String, Integer> grades) { }

    static final String[] TOPICS = {"bread", "hiking", "poetry", "football", "olive", "citadel", "music", "dolma", "chess", "photo"};

    static final String[][] CAPTION = {
            // bread
            {"Baking fresh bread at home with simple flour and yeast #bread #baking",
                    "طريقة خبز الخبز الطازج في البيت بدقيق وخميرة بسيطة #خبز_منزلي #مخبوزات",
                    "چۆنیەتی نان کردن لە ماڵەوە بە ئارد و هەویرترش #نان #ناندروستکردن",
                    "Çawa nanê teze li mal bi ard û hevîrtirş tê çêkirin #nan #nanpêjî"},
            // hiking
            {"Hiking in the mountains: trail tips for a long summer walk #hiking #mountains",
                    "المشي في الجبال: نصائح للمسار في رحلة صيفية طويلة #جبال #تسلق",
                    "پیاسە لە چیاکان: ڕێنمایی بۆ ڕێگایەکی درێژی هاوین #چیا #پیاسە",
                    "Meşa li çiyayan: şîretên rêyê ji bo rêwîtiyek havînê ya dirêj #çiya #meşîn"},
            // poetry and books
            {"Reading classic poetry and old books on a quiet evening #poetry #books",
                    "قراءة الشعر الكلاسيكي والكتب القديمة في أمسية هادئة #شعر #كتب",
                    "خوێندنەوەی شیعری کلاسیک و کتێبە کۆنەکان لە ئێوارەیەکی ئارام #شیعر #کتێب",
                    "Xwendina helbestên klasîk û pirtûkên kevn di êvarekî aram de #helbest #pirtûk"},
            // football
            {"Football match highlights: the best goals of the weekend #football #goals",
                    "أبرز لقطات مباراة كرة القدم: أجمل أهداف نهاية الأسبوع #كرة_القدم #أهداف",
                    "هایلایتی یاری تۆپی پێ: جوانترین گۆڵەکانی کۆتایی هەفتە #تۆپی_پێ #گۆڵ",
                    "Kurteyên maça futbolê: golên herî xweş ên dawiya hefteyê #futbol #gol"},
            // olive trees
            {"Growing olive trees in a small garden: watering and pruning #gardening #olive",
                    "زراعة أشجار الزيتون في حديقة صغيرة: السقي والتقليم #زيتون #بستنة",
                    "چاندنی دارزەیتوون لە باخچەیەکی بچووک: ئاودان و لق بڕین #زەیتوون #باخداری",
                    "Çandina darên zeytûnê di baxçeyekî biçûk de: avdan û çinîn #zeytûn #baxçevanî"},
            // citadel history
            {"The history of the old citadel and its ancient walls #history #citadel",
                    "تاريخ القلعة القديمة وأسوارها العتيقة #تاريخ #قلعة",
                    "مێژووی قەڵای کۆن و دیوارە دێرینەکانی #مێژوو #قەڵا",
                    "Dîroka keleha kevn û dîwarên wê yên berê #dîrok #kelha"},
            // folk music
            {"Traditional folk music with the oud and the drum #music #folk",
                    "الموسيقى الشعبية التقليدية بالعود والطبل #موسيقى #عود",
                    "مۆسیقای فۆلکلۆری کلاسیک بە عود و دەهۆڵ #مۆسیقا #دەهۆڵ",
                    "Muzîka gelêrî ya kevneşopî bi ûd û dehol #muzîk #dehol"},
            // dolma
            {"Cooking rice dolma with grape leaves for the family table #cooking #dolma",
                    "طبخ دولمة الأرز بورق العنب لمائدة العائلة #دولمة #طبخ",
                    "لێنانی دۆڵمەی برنج بە گەڵای هەڵوێر بۆ سفرەی خێزان #دۆڵمە #خواردن",
                    "Çêkirina dolmeya brinc bi pelên tirî ji bo sifra malbatê #dolme #xwarin"},
            // chess
            {"Chess opening ideas for beginners: control the center #chess #strategy",
                    "أفكار افتتاح الشطرنج للمبتدئين: سيطر على المركز #شطرنج #استراتيجية",
                    "بیرۆکەی دەستپێکردنی شەترەنج بۆ سەرەتاییەکان: ناوەند کۆنترۆڵ بکە #شەترەنج #ستراتیژی",
                    "Ramanên destpêkirina şetrencê ji bo nûbiran: navenda kontrol bike #şetrenc #stratejî"},
            // photography
            {"Landscape photography at sunrise: light and composition #photography #sunrise",
                    "تصوير المناظر الطبيعية عند الشروق: الضوء والتكوين #تصوير #شروق",
                    "وێنەگرتنی دیمەنی سروشت لە بەرەبەیاندا: ڕووناکی و پێکهاتە #وێنەگرتن #بەرەبەیان",
                    "Wênekêşana xwezayê di destpêka rojê de: ronahî û pêkhatin #wênekêşan #rojhilat"},
    };
    static final String[] LANGS = {"en", "ar", "ckb", "kmr"};

    /** Everyday engagement levels: modest, deterministic, slightly different per topic so engagement has something to order. */
    public static List<Doc> docs() {
        List<Doc> out = new ArrayList<>();
        for (int t = 0; t < TOPICS.length; t++) {
            for (int l = 0; l < 4; l++) {
                long views = 400 + 130L * t + 70L * l;
                out.add(new Doc(TOPICS[t] + "-" + LANGS[l], TOPICS[t], LANGS[l], CAPTION[t][l], views, views / 20, views / 90, views / 140, views / 110, 3 + t * 5 + l));
            }
        }
        // two same-language variants of every topic post: another relevant document each, with different wording, tags and engagement
        String[] suffix = {" Share your thoughts with us.", " شاركنا رأيك معنا.", " بیروڕاکانت لەگەڵمان هاوبەش بکە.", " Raya xwe bi me re parve bike."};
        String[] prefix = {"Quick note: ", "ملاحظة سريعة: ", "تێبینی خێرا: ", "Têbiniyeke bilez: "};
        for (int t = 0; t < TOPICS.length; t++) {
            for (int l = 0; l < 4; l++) {
                String base = CAPTION[t][l];
                int hash = base.indexOf('#');
                String bare = hash < 0 ? base : base.substring(0, hash).trim();
                String tags = hash < 0 ? "" : base.substring(hash);
                String firstTag = tags.isBlank() ? "" : tags.split(" ")[0];
                long views = 250 + 60L * t + 40L * l;
                out.add(new Doc(TOPICS[t] + "-" + LANGS[l] + "-v1", TOPICS[t], LANGS[l], bare + suffix[l] + " " + tags, views, views / 12, views / 60, views / 90, views / 70, 9 + t + l));
                out.add(new Doc(TOPICS[t] + "-" + LANGS[l] + "-v2", TOPICS[t], LANGS[l], prefix[l] + bare + " " + firstTag, views / 2, views / 40, views / 200, views / 300, views / 250, 20 + t * 2 + l));
            }
        }
        // distractors: share ordinary words with the topics, are about something else
        out.add(new Doc("d-en-1", "none", "en", "Our bakery sponsors the local football team this season #football #sponsor", 900, 90, 12, 6, 8, 6));
        out.add(new Doc("d-en-2", "none", "en", "Planning the summer holiday: the old city, the sea and the mountains of another country #travel #holiday", 800, 60, 9, 5, 6, 9));
        out.add(new Doc("d-ar-1", "none", "ar", "مخبز جديد يرعى فريق كرة القدم المحلي هذا الموسم #رعاية #مخبز", 900, 90, 12, 6, 8, 6));
        out.add(new Doc("d-ar-2", "none", "ar", "التخطيط للعطلة الصيفية في بلد آخر: البحر والجبال والمدينة القديمة #سفر #عطلة", 800, 60, 9, 5, 6, 9));
        out.add(new Doc("d-ckb-1", "none", "ckb", "نانەواخانەیەکی نوێ پشتگیری تیمی تۆپی پێی ناوخۆیی دەکات #پشتگیری #نانەواخانە", 900, 90, 12, 6, 8, 6));
        out.add(new Doc("d-ckb-2", "none", "ckb", "پلانداڕشتن بۆ پشووی هاوین لە وڵاتێکی تر: دەریا و چیا و شاری کۆن #گەشت #پشوو", 800, 60, 9, 5, 6, 9));
        out.add(new Doc("d-kmr-1", "none", "kmr", "Nanpêjxaneyeke nû piştgiriya tîma futbolê ya herêmî dike #piştgirî #nanpêjxane", 900, 90, 12, 6, 8, 6));
        out.add(new Doc("d-kmr-2", "none", "kmr", "Plansazkirina betlaneya havînê li welatekî din: derya, çiya û bajarê kevn #rêwîtî #betlane", 800, 60, 9, 5, 6, 9));
        // viral but irrelevant (huge counters) — engagement must not rescue them
        for (String l : LANGS) out.add(new Doc("viral-" + l, "none", l, switch (l) {
            case "ar" -> "جائزة كبيرة تابعنا واربح الآن #فوز #جائزة #تابعني #ترند";
            case "ckb" -> "خەڵاتی گەورە شوێنمان بکەوە و ببە براوە #خەڵات #براوە #ترێند";
            case "kmr" -> "Xelateke mezin me bişopîne û bibe serketî #xelat #serketî #trend";
            default -> "Huge giveaway follow us and win now #giveaway #win #follow #trending";
        }, 2_000_000, 600_000, 200_000, 150_000, 150_000, 1));
        // spam: stuffed with tags unrelated to the caption (olive topic)
        out.add(new Doc("spam-en", "none", "en", "olive trees olive trees olive trees olive trees olive trees #olive #fyp #viral #trending #follow4follow #giveaway #foryou #xyz #boost #likes #shop", 5000, 400, 40, 20, 30, 2));
        return out;
    }

    private static Map<String, Integer> same(String topic, String lang) {
        Map<String, Integer> g = new LinkedHashMap<>();
        for (String l : LANGS) {
            g.put(topic + "-" + l, l.equals(lang) ? 3 : 1);                         // the same topic in another language is "related" (grade 1)
            if (l.equals(lang)) { g.put(topic + "-" + l + "-v1", 2); g.put(topic + "-" + l + "-v2", 2); }   // same-language variants are good (grade 2)
        }
        return g;
    }

    /** ≈ 56 judged queries: plain, keyboard variants, diacritic-free, misspelled, tag, question, mixed-script, phrase. */
    public static List<Q> queries() {
        List<Q> q = new ArrayList<>();
        // 1) plain topic queries, one per topic per language
        String[][] plain = {
                {"baking bread", "خبز الخبز", "نان کردن", "nanê teze"},
                {"hiking mountains", "المشي في الجبال", "پیاسە لە چیاکان", "meşa li çiyayan"},
                {"classic poetry books", "الشعر الكلاسيكي والكتب", "شیعری کلاسیک و کتێب", "helbestên klasîk pirtûkên kevn"},
                {"football goals", "أهداف كرة القدم", "گۆڵەکانی یاری تۆپی پێ", "golên maça futbolê"},
                {"olive trees garden", "أشجار الزيتون", "دارزەیتوون", "darên zeytûnê"},
                {"old citadel history", "تاريخ القلعة", "مێژووی قەڵا", "dîroka keleha kevn"},
                {"folk music oud", "موسيقى شعبية عود", "مۆسیقای فۆلکلۆری عود", "muzîka gelêrî ûd"},
                {"rice dolma grape leaves", "دولمة ورق العنب", "دۆڵمەی برنج", "dolmeya brinc pelên tirî"},
                {"chess opening beginners", "افتتاح الشطرنج", "دەستپێکردنی شەترەنج", "destpêkirina şetrencê"},
                {"landscape photography sunrise", "تصوير الشروق", "وێنەگرتنی دیمەن", "wênekêşana xwezayê"},
        };
        for (int t = 0; t < TOPICS.length; t++) for (int l = 0; l < 4; l++) q.add(new Q(plain[t][l], LANGS[l], "TOPIC", same(TOPICS[t], LANGS[l])));
        // 2) keyboard variants and missing diacritics (the loose key's job)
        q.add(new Q("قهلای کون", "ckb", "TOPIC", same("citadel", "ckb")));                 // Sorani typed on an Arabic keyboard
        q.add(new Q("مێژووی قلای", "ckb", "TOPIC", same("citadel", "ckb")));
        q.add(new Q("زهيتوون", "ckb", "TOPIC", same("olive", "ckb")));                      // ە→ه, Arabic yeh
        q.add(new Q("شهترهنج", "ckb", "TOPIC", same("chess", "ckb")));
        q.add(new Q("dirok kelha", "kmr", "TOPIC", same("citadel", "kmr")));                // no î
        q.add(new Q("zeytune cinin", "kmr", "TOPIC", same("olive", "kmr")));                // no û î
        q.add(new Q("setrenc", "kmr", "TOPIC", same("chess", "kmr")));
        q.add(new Q("الاشجار الزيتون", "ar", "TOPIC", same("olive", "ar")));                // alef variants
        q.add(new Q("إفتتاح الشطرنج", "ar", "TOPIC", same("chess", "ar")));
        q.add(new Q("القَلْعَة القديمة", "ar", "TOPIC", same("citadel", "ar")));            // diacritics
        // 3) misspellings (fuzzy stage)
        q.add(new Q("photografy sunrise", "en", "TOPIC", same("photo", "en")));
        q.add(new Q("footbal goals", "en", "TOPIC", same("football", "en")));
        q.add(new Q("histroy citadel", "en", "TOPIC", same("citadel", "en")));
        // 4) tag queries
        q.add(new Q("#bread", "en", "TAG", same("bread", "en")));
        q.add(new Q("#خبز_منزلي", "ar", "TAG", same("bread", "ar")));
        q.add(new Q("#زەیتوون", "ckb", "TAG", same("olive", "ckb")));
        q.add(new Q("#futbol", "kmr", "TAG", same("football", "kmr")));
        q.add(new Q("#chess", "en", "TAG", same("chess", "en")));
        // 5) questions
        q.add(new Q("how to bake bread at home", "en", "QUESTION", same("bread", "en")));
        q.add(new Q("كيف أتعلم افتتاح الشطرنج", "ar", "QUESTION", same("chess", "ar")));
        q.add(new Q("چۆن نان بکەم لە ماڵەوە", "ckb", "QUESTION", same("bread", "ckb")));
        q.add(new Q("çawa nan çêbikim li mal", "kmr", "QUESTION", same("bread", "kmr")));
        // 6) mixed script / phrase / hard negatives (words that also occur in distractors)
        q.add(new Q("\"old citadel\"", "en", "TOPIC", same("citadel", "en")));
        q.add(new Q("football bakery", "en", "TOPIC", new LinkedHashMap<>(Map.of("football-en", 3, "d-en-1", 2))));
        q.add(new Q("Nibras olive trees", "en", "TOPIC", same("olive", "en")));
        return q;
    }
}
