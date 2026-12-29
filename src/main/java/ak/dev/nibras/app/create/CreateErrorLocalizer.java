package ak.dev.nibras.app.create;

import ak.dev.nibras.app.common.exception.AppException;
import ak.dev.nibras.app.common.exception.ErrorMessageLocalizer;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.stereotype.Component;

import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * Translates the create-flow error codes (docs/create/CREATE_FLOW.md section 9) by {@code X-App-Language}, then {@code ?lang=},
 * then {@code Accept-Language}. Only these codes are touched; the code and details never change. The Arabic, Sorani and
 * Kurmanji texts are DRAFTS that need native proofreading.
 */
@Component
public class CreateErrorLocalizer implements ErrorMessageLocalizer {

    static final Map<String, Map<String, String>> TEXTS = Map.ofEntries(
            Map.entry("IDEMPOTENCY_KEY_REQUIRED", t("Something went wrong. Please try again.", "حدث خطأ ما. يرجى المحاولة مرة أخرى.", "هەڵەیەک ڕوویدا. تکایە دووبارە هەوڵ بدەرەوە.", "Tiştek şaş çû. Ji kerema xwe dîsa biceribîne.")),
            Map.entry("TOO_MANY_ITEMS", t("You can add up to 10 photos or videos.", "يمكنك إضافة ما يصل إلى 10 صور أو مقاطع فيديو.", "دەتوانیت تا ١٠ وێنە یان ڤیدیۆ زیاد بکەیت.", "Tu dikarî heta 10 wêne an vîdyoyan lê zêde bikî.")),
            Map.entry("INVALID_KIND", t("That cannot be created here.", "لا يمكن إنشاء هذا هنا.", "ئەمە لێرە دروست ناکرێت.", "Ev li vir nayê afirandin.")),
            Map.entry("INVALID_ITEMS", t("These files do not fit this kind of post.", "هذه الملفات لا تناسب هذا النوع من المنشورات.", "ئەم فایلانە لەگەڵ ئەم جۆرە پۆستە ناگونجێن.", "Ev pelan ji bo vî cureyê posta ne guncan in.")),
            Map.entry("LAYOUT_INVALID", t("That layout does not work for these photos or videos.", "هذا التخطيط لا يناسب هذه الصور أو مقاطع الفيديو.", "ئەم ڕێکخستنە بۆ ئەم وێنە یان ڤیدیۆیانە ناگونجێت.", "Ev şêwe ji bo van wêne an vîdyoyan nabe.")),
            Map.entry("MEDIA_NOT_FOUND", t("We could not find that upload.", "لم نتمكن من العثور على هذا الرفع.", "نەمانتوانی ئەم بارکردنە بدۆزینەوە.", "Me ev barkirin nedît.")),
            Map.entry("JOB_NOT_FOUND", t("This upload is not available.", "هذا الرفع غير متاح.", "ئەم بارکردنە بەردەست نییە.", "Ev barkirin ne berdest e.")),
            Map.entry("DRAFT_NOT_FOUND", t("This draft is not available.", "هذه المسودة غير متاحة.", "ئەم ڕەشنووسە بەردەست نییە.", "Ev reşnivîs ne berdest e.")),
            Map.entry("ILLEGAL_TRANSITION", t("That is not possible right now.", "هذا غير ممكن الآن.", "ئەمە لە ئێستادا ناکرێت.", "Ev niha nabe.")),
            Map.entry("ITEM_ALREADY_ATTACHED", t("This item already has an upload.", "هذا العنصر لديه رفع بالفعل.", "ئەم بابەتە پێشتر بارکراوە.", "Vê tiştê berê barkirinek heye.")),
            Map.entry("TOO_MANY_ACTIVE_JOBS", t("You have too many unfinished uploads. Wait for one to finish.", "لديك عدد كبير من عمليات الرفع غير المكتملة. انتظر حتى تنتهي إحداها.", "بارکردنی ناتەواوت زۆرە. چاوەڕێ بکە تا یەکێکیان تەواو دەبێت.", "Gelek barkirinên te yên neqediyayî hene. Heta yek biqede bisekine.")),
            Map.entry("DRAFT_TOO_LARGE", t("This draft is too large to save.", "هذه المسودة كبيرة جدًا للحفظ.", "ئەم ڕەشنووسە زۆر گەورەیە بۆ پاشەکەوتکردن.", "Ev reşnivîs pir mezin e ku were tomarkirin.")),
            Map.entry("TOO_MANY_DRAFTS", t("You have too many drafts. Delete one first.", "لديك عدد كبير من المسودات. احذف واحدة أولًا.", "ڕەشنووسی زۆرت هەیە. سەرەتا یەکێکیان بسڕەوە.", "Gelek reşnivîsên te hene. Pêşî yekê jê bibe.")),
            Map.entry("CREATE_DISABLED", t("Creating is not available right now.", "الإنشاء غير متاح حاليًا.", "دروستکردن لە ئێستادا بەردەست نییە.", "Afirandin niha ne berdest e.")));

    private static Map<String, String> t(String en, String ar, String ckb, String kmr) {
        return Map.of("en", en, "ar", ar, "ckb", ckb, "kmr", kmr);
    }

    @Override
    public Optional<String> localize(AppException ex, HttpServletRequest request) {
        if (ex == null || ex.getErrorCode() == null) return Optional.empty();
        Map<String, String> m = TEXTS.get(ex.getErrorCode());
        if (m == null) return Optional.empty();
        return Optional.ofNullable(m.get(language(request)));
    }

    static String language(HttpServletRequest request) {
        String raw = null;
        if (request != null) {
            raw = request.getHeader("X-App-Language");
            if (raw == null || raw.isBlank()) raw = request.getParameter("lang");
            if (raw == null || raw.isBlank()) raw = request.getHeader("Accept-Language");
        }
        if (raw == null || raw.isBlank()) return "en";
        String first = raw.split(",")[0].trim().toLowerCase(Locale.ROOT).replace('_', '-');
        if (first.startsWith("ckb") || first.equals("ku-arab") || first.startsWith("ku-iq")) return "ckb";
        if (first.startsWith("kmr") || first.startsWith("ku")) return "kmr";
        if (first.startsWith("ar")) return "ar";
        return "en";
    }
}
