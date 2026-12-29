package ak.dev.nibras.app.user.privacy;

import ak.dev.nibras.app.common.exception.AppException;
import ak.dev.nibras.app.common.exception.ErrorMessageLocalizer;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.stereotype.Component;

import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * Translates the privacy error codes (docs/privacy/PRIVATE_ACCOUNTS.md §7) by {@code X-App-Language}, then
 * {@code ?lang=}, then {@code Accept-Language}. Only these codes are touched; the code and details never change.
 * The Arabic, Sorani and Kurmanji texts are DRAFTS that need native proofreading.
 */
@Component
public class PrivacyErrorLocalizer implements ErrorMessageLocalizer {

    static final Map<String, Map<String, String>> TEXTS = Map.of(
            PrivacyErrors.ACCOUNT_PRIVATE, Map.of(
                    "en", "This account is private.",
                    "ar", "هذا الحساب خاص.",
                    "ckb", "ئەم هەژمارە تایبەتە.",
                    "kmr", "Ev hesab taybet e."),
            PrivacyErrors.FOLLOW_REQUEST_NOT_FOUND, Map.of(
                    "en", "There is no pending follow request from this person.",
                    "ar", "لا يوجد طلب متابعة معلّق من هذا الشخص.",
                    "ckb", "هیچ داواکاریی شوێنکەوتنێکی چاوەڕوان لەم کەسەوە نییە.",
                    "kmr", "Ji vî kesî ti daxwaza şopandinê ya li bendê tune ye."),
            PrivacyErrors.FOLLOW_REQUEST_RATE_LIMITED, Map.of(
                    "en", "You've sent too many follow requests. Try again later.",
                    "ar", "لقد أرسلت طلبات متابعة كثيرة جدًا. حاول مرة أخرى لاحقًا.",
                    "ckb", "داواکاریی شوێنکەوتنی زۆرت ناردووە. دواتر هەوڵ بدەرەوە.",
                    "kmr", "We gelek daxwazên şopandinê şandine. Paşê dîsa biceribîne."),
            PrivacyErrors.LIST_OWNER_ONLY, Map.of(
                    "en", "Only the account owner can see this list.",
                    "ar", "يمكن لصاحب الحساب فقط رؤية هذه القائمة.",
                    "ckb", "تەنها خاوەنی هەژمارەکە دەتوانێت ئەم لیستە ببینێت.",
                    "kmr", "Tenê xwediyê hesabê dikare vê lîsteyê bibîne."),
            PrivacyErrors.INVALID_ACCOUNT_PRIVACY, Map.of(
                    "en", "Account privacy must be PUBLIC or PRIVATE.",
                    "ar", "يجب أن تكون خصوصية الحساب عامة أو خاصة.",
                    "ckb", "تایبەتمەندیی هەژمار دەبێت گشتی یان تایبەت بێت.",
                    "kmr", "Nepenîtiya hesabê divê giştî an taybet be."));

    @Override
    public Optional<String> localize(AppException ex, HttpServletRequest request) {
        if (ex == null || ex.getErrorCode() == null) return Optional.empty();
        Map<String, String> t = TEXTS.get(ex.getErrorCode());
        if (t == null) return Optional.empty();
        return Optional.ofNullable(t.get(language(request)));
    }

    static String language(HttpServletRequest request) {
        String raw = null;
        if (request != null) {
            raw = request.getHeader("X-App-Language");
            if (raw == null || raw.isBlank()) raw = request.getParameter("lang");
            if (raw == null || raw.isBlank()) raw = request.getHeader("Accept-Language");
        }
        return normalize(raw);
    }

    static String normalize(String raw) {
        if (raw == null || raw.isBlank()) return "en";
        String first = raw.split(",")[0].trim().toLowerCase(Locale.ROOT).replace('_', '-');
        if (first.startsWith("ckb") || first.equals("ku-arab") || first.startsWith("ku-iq")) return "ckb";
        if (first.startsWith("kmr") || first.startsWith("ku")) return "kmr";
        if (first.startsWith("ar")) return "ar";
        return "en";
    }
}
