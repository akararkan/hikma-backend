package ak.dev.nibras.app.common.security;

import ak.dev.nibras.app.common.exception.AppException;
import ak.dev.nibras.app.common.exception.ErrorLanguage;
import ak.dev.nibras.app.common.exception.ErrorMessageLocalizer;
import ak.dev.nibras.app.common.messages.AdminOpsMessages;
import ak.dev.nibras.app.common.messages.RbacMessages;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.Optional;

import static ak.dev.nibras.app.common.exception.ErrorLanguage.t;

/**
 * Translates the RBAC error codes (docs/security/RBAC.md) by {@code X-App-Language}, then {@code ?lang=}, then
 * {@code Accept-Language}. Only these codes are touched; the code, status and details never change. The Arabic, Sorani and
 * Kurmanji texts are DRAFTS that need native proofreading (docs/security/RBAC.md §10). The two impersonation codes that
 * the JWT filter writes itself ({@code IMPERSONATION_READ_ONLY}, {@code IMPERSONATION_PRIVATE_BLOCKED}) use
 * {@link #textFor} directly, because that filter does not go through the global exception handler.
 */
@Component
public class RbacErrorLocalizer implements ErrorMessageLocalizer {

    /** Code of the read-only impersonation refusal — written by the JWT filter, English text lives there. */
    public static final String IMPERSONATION_READ_ONLY = "IMPERSONATION_READ_ONLY";

    public static final Map<String, Map<String, String>> TEXTS = Map.ofEntries(
            Map.entry(RbacMessages.CONTENT_EDIT_FORBIDDEN, t(RbacMessages.CONTENT_EDIT_FORBIDDEN_MSG,
                    "يمكن للكاتب وحده تعديل هذا. يمكن للمشرفين إزالة المحتوى المخالف للقواعد، لكن لا يمكنهم تغييره.",
                    "تەنها نووسەر دەتوانێت ئەمە دەستکاری بکات. بەڕێوەبەران دەتوانن ناوەڕۆکی پێچەوانەی یاساکان لابەرن، بەڵام ناتوانن بیگۆڕن.",
                    "Tenê nivîskar dikare vê biguherîne. Rêvebir dikarin naveroka ku rêgezan binpê dike rakin, lê nikarin wê biguherînin.")),
            Map.entry(RbacMessages.CONTENT_DELETE_FORBIDDEN, t(RbacMessages.CONTENT_DELETE_FORBIDDEN_MSG,
                    "يمكن للكاتب وحده حذف هذا.",
                    "تەنها نووسەر دەتوانێت ئەمە بسڕێتەوە.",
                    "Tenê nivîskar dikare vê jê bibe.")),
            Map.entry(RbacMessages.MODERATION_ADMIN_ONLY, t(RbacMessages.MODERATION_ADMIN_ONLY_MSG,
                    "يمكن للمشرف وحده تنفيذ هذا الإجراء.",
                    "تەنها بەڕێوەبەر دەتوانێت ئەم کردارە ئەنجام بدات.",
                    "Tenê rêvebir dikare vê çalakiyê bike.")),
            Map.entry(RbacMessages.TAKEDOWN_REASON_REQUIRED, t(RbacMessages.TAKEDOWN_REASON_REQUIRED_MSG,
                    "السبب مطلوب عند إزالة محتوى شخص آخر (5 أحرف على الأقل).",
                    "کاتی لابردنی ناوەڕۆکی کەسێکی دیکە هۆکار پێویستە (لانیکەم ٥ پیت).",
                    "Dema naveroka kesekî din tê rakirin sedem pêwîst e (herî kêm 5 tîp).")),
            Map.entry(RbacMessages.ROLE_INVALID, t(RbacMessages.ROLE_INVALID_MSG,
                    "يجب أن يكون الدور USER أو ADMIN.",
                    "ڕۆڵ دەبێت USER یان ADMIN بێت.",
                    "Rol divê USER an ADMIN be.")),
            Map.entry(RbacMessages.LAST_ADMIN, t(RbacMessages.LAST_ADMIN_MSG,
                    "لا يمكن تنزيل رتبة المشرف الأخير أو تعطيله.",
                    "دوایین بەڕێوەبەر ناتوانرێت پلەکەی دابەزێنرێت یان ناچالاک بکرێت.",
                    "Rêvebirê dawî nayê daxistin an neçalak kirin.")),
            Map.entry(RbacMessages.IMPERSONATION_PRIVATE_BLOCKED, t(RbacMessages.IMPERSONATION_PRIVATE_BLOCKED_MSG,
                    "لا يمكن عرض المحادثات الخاصة أثناء العرض كمستخدم.",
                    "لە کاتی بینین وەک بەکارهێنەر ناتوانرێت گفتوگۆ تایبەتەکان ببینرێن.",
                    "Dema wekî bikarhênerek tê dîtin, axaftinên taybet nayên dîtin.")),
            Map.entry(IMPERSONATION_READ_ONLY, t("Impersonation sessions are read-only.",
                    "جلسات العرض كمستخدم للقراءة فقط.",
                    "دانیشتنەکانی بینین وەک بەکارهێنەر تەنها بۆ خوێندنەوەن.",
                    "Rûniştinên dîtina wekî bikarhêner tenê ji bo xwendinê ne.")),
            Map.entry(AdminOpsMessages.IMPERSONATION_REASON_REQUIRED, t(AdminOpsMessages.IMPERSONATION_REASON_REQUIRED_MSG,
                    "مطلوب سبب لا يقل عن 10 أحرف للعرض كمستخدم.",
                    "بۆ بینین وەک بەکارهێنەر هۆکارێک لانیکەم ١٠ پیت پێویستە.",
                    "Ji bo dîtina wekî bikarhêner sedemek bi kêmanî 10 tîp pêwîst e.")),
            Map.entry(AdminOpsMessages.IMPERSONATION_TARGET_ADMIN, t(AdminOpsMessages.IMPERSONATION_TARGET_ADMIN_MSG,
                    "لا يمكن عرض حسابات المشرفين كمستخدم.",
                    "ناتوانرێت بەڕێوەبەران وەک بەکارهێنەر ببینرێن.",
                    "Rêvebir nayên dîtin wekî bikarhêner.")));

    @Override
    public Optional<String> localize(AppException ex, HttpServletRequest request) {
        if (ex == null || ex.getErrorCode() == null) return Optional.empty();
        return ErrorLanguage.pick(TEXTS, ex.getErrorCode(), request);
    }

    /** The text for {@code code} in the request's language, or {@code english} when the code has no entry. */
    public static String textFor(String code, HttpServletRequest request, String english) {
        return ErrorLanguage.pick(TEXTS, code, request).orElse(english);
    }
}
