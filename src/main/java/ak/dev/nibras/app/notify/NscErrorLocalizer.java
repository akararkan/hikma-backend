package ak.dev.nibras.app.notify;

import ak.dev.nibras.app.common.exception.AppException;
import ak.dev.nibras.app.common.exception.ErrorLanguage;
import ak.dev.nibras.app.common.exception.ErrorMessageLocalizer;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static ak.dev.nibras.app.common.exception.ErrorLanguage.t;

/**
 * Arabic / Sorani / Kurmanji texts for the notifications, share and links error codes. English is returned as thrown and
 * the {@code code} never changes. <b>All non-English wording is a DRAFT for native-speaker proofreading</b>
 * (docs/notifications/LOCALE_STRINGS.md).
 */
@Component
public class NscErrorLocalizer implements ErrorMessageLocalizer {

    private static final Pattern NUMBER = Pattern.compile("(\\d+)");

    static final Map<String, Map<String, String>> BY_CODE = Map.ofEntries(
            Map.entry(NscErrors.FEATURE_DISABLED, t(NscErrors.FEATURE_DISABLED_MSG,
                    "هذه الميزة متوقفة.", "ئەم تایبەتمەندییە کۆکراوەتەوە.", "Ev taybetmendî hatiye vemirandin.")),
            Map.entry(NscErrors.NOTIFICATION_BAD_CURSOR, t(NscErrors.NOTIFICATION_BAD_CURSOR_MSG,
                    "مؤشر الصفحة غير صالح.", "نیشاندەری پەڕە دروست نییە.", "Nîşankera rûpelê ne derbasdar e.")),
            Map.entry(NscErrors.NOTIFICATION_BAD_FILTER, t(NscErrors.NOTIFICATION_BAD_FILTER_MSG,
                    "مرشّح الإشعارات غير معروف.", "فلتەری ئاگادارکردنەوە نەناسراوە.", "Parzûna agahdariyan nayê nasîn.")),
            Map.entry(NscErrors.NOTIFICATION_CATEGORY_LOCKED, t(NscErrors.NOTIFICATION_CATEGORY_LOCKED_MSG,
                    "لا يمكن إيقاف إشعارات الأمان.", "ئاگادارکردنەوەکانی ئاسایش ناتوانرێت بکوژێنرێنەوە.", "Agahdariyên ewlehiyê nayên vemirandin.")),
            Map.entry(NscErrors.NOTIFICATION_SETTINGS_INVALID, t(NscErrors.NOTIFICATION_SETTINGS_INVALID_MSG,
                    "إعدادات الإشعارات غير صالحة.", "ڕێکخستنەکانی ئاگادارکردنەوە دروست نین.", "Mîhengên agahdariyan ne derbasdar in.")),
            Map.entry(NscErrors.PUSH_DEVICE_RATE_LIMITED, t(NscErrors.PUSH_DEVICE_RATE_LIMITED_MSG,
                    "تسجيلات كثيرة للأجهزة. حاول بعد دقيقة.", "تۆمارکردنی ئامێری زۆر. دوای خولەکێک هەوڵبدەرەوە.", "Tomarkirina cîhazan pir e. Piştî deqeyekê dîsa bicerbîne.")),
            Map.entry(NscErrors.SHARE_NO_RECIPIENTS, t(NscErrors.SHARE_NO_RECIPIENTS_MSG,
                    "اختر شخصًا أو مجموعة واحدة على الأقل.", "بەلایەنی کەمەوە یەک کەس یان گروپ هەڵبژێرە.", "Herî kêm kesek an komek hilbijêre.")),
            Map.entry(NscErrors.SHARE_IDEMPOTENCY_KEY_REQUIRED, t(NscErrors.SHARE_IDEMPOTENCY_KEY_REQUIRED_MSG,
                    "مفتاح منع التكرار مطلوب.", "کلیلی دووبارەنەبوونەوە پێویستە.", "Mifteya dubarenebûnê pêwîst e.")),
            Map.entry(NscErrors.SHARE_NOT_ALLOWED, t(NscErrors.SHARE_NOT_ALLOWED_MSG,
                    "لا يمكن مشاركة هذا المحتوى.", "ئەم ناوەڕۆکە ناتوانرێت هاوبەش بکرێت.", "Ev naverok nayê parvekirin.")),
            Map.entry(NscErrors.SHARE_CONTENT_NOT_FOUND, t(NscErrors.SHARE_CONTENT_NOT_FOUND_MSG,
                    "هذا المحتوى غير متاح.", "ئەم ناوەڕۆکە بەردەست نییە.", "Ev naverok nayê dîtin.")),
            Map.entry(NscErrors.SHARE_RATE_LIMITED, t(NscErrors.SHARE_RATE_LIMITED_MSG,
                    "تشارك بسرعة كبيرة. حاول بعد لحظة.", "زۆر خێرا هاوبەش دەکەیت. کەمێکی تر هەوڵبدەرەوە.", "Tu pir zû parve dikî. Piştî demekê dîsa bicerbîne.")),
            Map.entry(NscErrors.SHARE_LINK_NOT_ALLOWED, t(NscErrors.SHARE_LINK_NOT_ALLOWED_MSG,
                    "لا يمكن إنشاء رابط لهذا المحتوى.", "بۆ ئەم ناوەڕۆکە لینک دروست ناکرێت.", "Ji bo vê naverokê girêdan nayê çêkirin.")),
            Map.entry(NscErrors.LINK_NOT_FOUND, t(NscErrors.LINK_NOT_FOUND_MSG,
                    "هذا المحتوى غير متاح.", "ئەم ناوەڕۆکە بەردەست نییە.", "Ev naverok nayê dîtin.")),
            Map.entry(NscErrors.LINK_REVOKED, t(NscErrors.LINK_REVOKED_MSG,
                    "لم يعد هذا الرابط فعّالًا.", "ئەم لینکە چیتر چالاک نییە.", "Ev girêdan êdî çalak nîne.")));

    /** {@code SHARE_TOO_MANY_RECIPIENTS} carries the limit: "You can share with up to 10 people at a time." */
    static final Map<String, String> TOO_MANY = t(NscErrors.SHARE_TOO_MANY_RECIPIENTS_MSG,
            "يمكنك المشاركة مع %d أشخاص كحد أقصى في المرة الواحدة.", "دەتوانیت لەیەک کاتدا لەگەڵ %d کەس هاوبەش بکەیت.",
            "Tu dikarî di carekê de bi herî zêde %d kesan re parve bikî.");

    @Override
    public Optional<String> localize(AppException ex, HttpServletRequest request) {
        if (ex == null || ex.getErrorCode() == null) return Optional.empty();
        if (NscErrors.SHARE_TOO_MANY_RECIPIENTS.equals(ex.getErrorCode())) {
            String lang = ErrorLanguage.of(request);
            if (lang.equals("en")) return Optional.empty();
            Matcher m = ex.getMessage() == null ? null : NUMBER.matcher(ex.getMessage());
            if (m == null || !m.find()) return Optional.empty();
            return Optional.of(TOO_MANY.get(lang).formatted(Integer.parseInt(m.group(1))));
        }
        return ErrorLanguage.pick(BY_CODE, ex.getErrorCode(), request);
    }
}
