package ak.dev.nibras.app.chat.group;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * The group system-message catalog in Arabic, Sorani, Kurmanji and English (spec §7.6).
 *
 * <p>Every entry is a DRAFT: the Arabic follows the usual conventions, the Sorani and Kurmanji lines are machine-grade
 * drafts and <b>must be proofread by native speakers</b> (the API reports {@code needsNativeReview} for them) before
 * release. Names are wrapped in first-strong isolates (U+2068 … U+2069) so an Arabic sentence containing a Latin handle
 * — or the reverse — renders in the right order. Plural forms follow the CLDR categories of the language.</p>
 *
 * <p>The server writes the English line as the message body (what every older client shows) and the key + parameters
 * as {@code systemParams}; a new client renders {@code catalog(lang)} itself.</p>
 */
public final class GroupI18n {
    private GroupI18n() {}

    public static final List<String> LANGUAGES = List.of("en", "ar", "ckb", "kmr");
    public static final char FSI = '⁨', PDI = '⁩';
    private static final ObjectMapper JSON = new ObjectMapper();

    /** key → (lang → template). Placeholders: {actor} {target} {n} {title} {duration}. Plural keys end in .one/.two/.few/.many/.other. */
    private static final Map<String, Map<String, String>> T = new LinkedHashMap<>();

    private static void put(String key, String en, String ar, String ckb, String kmr) {
        T.put(key, Map.of("en", en, "ar", ar, "ckb", ckb, "kmr", kmr));
    }

    static {
        put("chat.group.created", "{actor} created the group", "أنشأ {actor} المجموعة", "{actor} گرووپەکەی دروستکرد", "{actor} komê çêkir");
        put("chat.group.member_added.one", "{actor} added {target}", "أضاف {actor} {target}", "{actor} {target}ی زیادکرد", "{actor} {target} lê zêde kir");
        put("chat.group.member_added.two", "{actor} added 2 members", "أضاف {actor} عضوين", "{actor} دوو ئەندامی زیادکرد", "{actor} du endam lê zêde kirin");
        put("chat.group.member_added.few", "{actor} added {n} members", "أضاف {actor} {n} أعضاء", "{actor} {n} ئەندامی زیادکرد", "{actor} {n} endam lê zêde kirin");
        put("chat.group.member_added.many", "{actor} added {n} members", "أضاف {actor} {n} عضوًا", "{actor} {n} ئەندامی زیادکرد", "{actor} {n} endam lê zêde kirin");
        put("chat.group.member_added.other", "{actor} added {n} members", "أضاف {actor} {n} عضوًا", "{actor} {n} ئەندامی زیادکرد", "{actor} {n} endam lê zêde kirin");
        put("chat.group.member_joined", "{actor} joined the group", "انضم {actor} إلى المجموعة", "{actor} چووە ناو گرووپەکە", "{actor} tevlî komê bû");
        put("chat.group.member_left", "{actor} left", "غادر {actor} المجموعة", "{actor} گرووپەکەی بەجێهێشت", "{actor} ji komê derket");
        put("chat.group.member_removed", "{actor} removed {target}", "أزال {actor} {target}", "{actor} {target}ی لابرد", "{actor} {target} ji komê derxist");
        put("chat.group.member_banned", "{actor} banned {target}", "حظر {actor} {target}", "{actor} {target}ی قەدەغە کرد", "{actor} {target} qedexe kir");
        put("chat.group.admin_added", "{actor} made {target} an admin", "جعل {actor} {target} مشرفًا", "{actor} {target}ی کرد بە بەڕێوەبەر", "{actor} {target} kir rêvebir");
        put("chat.group.admin_removed", "{actor} removed {target} as admin", "أزال {actor} {target} من الإشراف", "{actor} {target}ی لە بەڕێوەبەری لابرد", "{actor} rêvebirtiya {target} ji holê rakir");
        put("chat.group.title_changed", "{actor} changed the group name to “{title}”", "غيّر {actor} اسم المجموعة إلى «{title}»", "{actor} ناوی گرووپەکەی گۆڕی بۆ «{title}»", "{actor} navê komê guhert bo “{title}”");
        put("chat.group.description_changed", "{actor} changed the group description", "غيّر {actor} وصف المجموعة", "{actor} وەسفی گرووپەکەی گۆڕی", "{actor} danasîna komê guhert");
        put("chat.group.avatar_changed", "{actor} changed the group photo", "غيّر {actor} صورة المجموعة", "{actor} وێنەی گرووپەکەی گۆڕی", "{actor} wêneyê komê guhert");
        put("chat.group.permissions_changed", "{actor} changed the group permissions", "غيّر {actor} أذونات المجموعة", "{actor} مۆڵەتەکانی گرووپەکەی گۆڕی", "{actor} destûrên komê guhertin");
        put("chat.group.invite_reset", "{actor} reset the invite link", "أعاد {actor} تعيين رابط الدعوة", "{actor} بەستەری بانگێشتەکەی نوێکردەوە", "{actor} lînka vexwendinê nû kir");
        put("chat.group.disappearing_on", "{actor} turned on disappearing messages ({duration})", "فعّل {actor} الرسائل المؤقتة ({duration})", "{actor} نامە ونبووەکانی چالاک کرد ({duration})", "{actor} peyamên winda dibin vekir ({duration})");
        put("chat.group.disappearing_off", "{actor} turned off disappearing messages", "أوقف {actor} الرسائل المؤقتة", "{actor} نامە ونبووەکانی ناچالاک کرد", "{actor} peyamên winda dibin vemirand");
        put("chat.group.message_pinned", "{actor} pinned a message", "ثبّت {actor} رسالة", "{actor} نامەیەکی چەسپاند", "{actor} peyamek sabît kir");
        put("chat.group.message_unpinned", "{actor} unpinned a message", "ألغى {actor} تثبيت رسالة", "{actor} چەسپاندنی نامەیەکی هەڵوەشاندەوە", "{actor} sabîtkirina peyamekê rakir");
        // BF1: events and meeting points (drafts — need native proofreading like the rest of this table)
        put("chat.group.event_created", "{actor} created an event: “{title}”", "أنشأ {actor} حدثًا: «{title}»", "{actor} ڕووداوێکی دروستکرد: «{title}»", "{actor} bûyerek çêkir: “{title}”");
        put("chat.group.meeting_point_created", "{actor} shared a meeting point: “{title}”", "شارك {actor} نقطة التقاء: «{title}»", "{actor} خاڵێکی کۆبوونەوەی هاوبەش کرد: «{title}»", "{actor} xaleke hevdîtinê parve kir: “{title}”");
        put("chat.group.event_updated", "{actor} changed the event “{title}”", "غيّر {actor} الحدث «{title}»", "{actor} ڕووداوی «{title}»ی گۆڕی", "{actor} bûyera “{title}” guhert");
        put("chat.group.event_cancelled", "{actor} cancelled the event “{title}”", "ألغى {actor} الحدث «{title}»", "{actor} ڕووداوی «{title}»ی هەڵوەشاندەوە", "{actor} bûyera “{title}” betal kir");
        put("chat.group.ownership_transferred", "{actor} transferred ownership to {target}", "نقل {actor} الملكية إلى {target}", "{actor} خاوەندارێتی گواستەوە بۆ {target}", "{actor} xwedîtî da {target}");
    }

    /** Plural category of {@code n} for the language (CLDR): Arabic has six, the others two. */
    public static String pluralCategory(String lang, long n) {
        if ("ar".equals(lang)) {
            if (n == 0) return "zero";
            if (n == 1) return "one";
            if (n == 2) return "two";
            long m = n % 100;
            if (m >= 3 && m <= 10) return "few";
            if (m >= 11 && m <= 99) return "many";
            return "other";
        }
        return n == 1 ? "one" : "other";
    }

    /** Wraps a name in first-strong isolates so mixed-script sentences keep their order. */
    public static String isolate(String name) {
        return name == null ? "" : FSI + name + PDI;
    }

    /** Renders {@code key} for {@code lang}; unknown key/language fall back to English, then to the key itself. */
    public static String render(String lang, String key, Map<String, ?> params) {
        String l = lang == null ? "en" : lang.toLowerCase(Locale.ROOT);
        String k = key;
        if (!T.containsKey(k) && params != null && params.get("n") instanceof Number num) {
            k = key + "." + pluralCategory(l, num.longValue());
            if (!T.containsKey(k)) k = key + ".other";
        }
        Map<String, String> row = T.get(k);
        if (row == null) return key;
        String tpl = row.getOrDefault(l, row.get("en"));
        if (params != null) {
            for (Map.Entry<String, ?> e : params.entrySet()) {
                String v = String.valueOf(e.getValue());
                boolean isName = e.getKey().equals("actor") || e.getKey().equals("target") || e.getKey().equals("title");
                tpl = tpl.replace("{" + e.getKey() + "}", isName ? isolate(v) : v);
            }
        }
        return tpl;
    }

    /** The English fallback line stored as the message body. */
    public static String english(String key, Map<String, ?> params) { return render("en", key, params); }

    /** {@code {"k":"chat.group.member_added","p":{...}}} — what a new client localizes. */
    public static String paramsJson(String key, Map<String, ?> params) {
        Map<String, Object> o = new LinkedHashMap<>();
        o.put("k", key);
        o.put("p", params == null ? Map.of() : params);
        try { return JSON.writeValueAsString(o); } catch (JsonProcessingException e) { return null; }
    }

    /** The catalog for one language, flagged for native review where it is a draft. */
    public static Map<String, Object> catalog(String lang) {
        String l = lang == null ? "en" : lang.toLowerCase(Locale.ROOT);
        if (!LANGUAGES.contains(l)) l = "en";
        Map<String, String> strings = new LinkedHashMap<>();
        for (Map.Entry<String, Map<String, String>> e : T.entrySet()) strings.put(e.getKey(), e.getValue().getOrDefault(l, e.getValue().get("en")));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("language", l);
        out.put("strings", strings);
        out.put("needsNativeReview", !"en".equals(l));
        return out;
    }

    public static Map<String, Map<String, String>> all() { return T; }
}
