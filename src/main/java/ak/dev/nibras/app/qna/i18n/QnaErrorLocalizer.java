package ak.dev.nibras.app.qna.i18n;

import ak.dev.nibras.app.common.exception.AppException;
import ak.dev.nibras.app.common.exception.ErrorLanguage;
import ak.dev.nibras.app.common.exception.ErrorMessageLocalizer;
import ak.dev.nibras.app.common.messages.QnaMessages;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static ak.dev.nibras.app.common.exception.ErrorLanguage.t;

/**
 * Translates the Q&amp;A error texts (docs/qna/QNA_V2.md §6) by {@code X-App-Language}, then {@code ?lang=}, then
 * {@code Accept-Language}. The code, status and details never change; only {@code message} does. The Arabic, Sorani and
 * Kurmanji texts are DRAFTS that need native proofreading.
 *
 * <p>Two tables, because Q&amp;A has two kinds of error. Codes that are specific to one message are keyed by
 * <b>code</b> ({@link #BY_CODE}). Several refusals share a generic code ({@code ACCESS_FORBIDDEN},
 * {@code EMPTY_TITLE}…), so those are keyed by their exact English <b>message</b> constant
 * ({@link #BY_MESSAGE}) — editing the English text in {@link QnaMessages} moves the key with it.</p>
 */
@Component
public class QnaErrorLocalizer implements ErrorMessageLocalizer {

    /** {@code ANSWER_LIMIT_REACHED} carries the cap in its message: "Maximum number of answers (5) reached". */
    private static final Pattern LIMIT = Pattern.compile("\\((\\d+)\\)");

    static final Map<String, Map<String, String>> BY_CODE = Map.ofEntries(
            Map.entry(QnaMessages.QUESTION_CLOSED, t(QnaMessages.QUESTION_CLOSED_MSG,
                    "هذا السؤال مغلق.", "ئەم پرسیارە داخراوە.", "Ev pirs girtî ye.")),
            Map.entry(QnaMessages.ANSWERS_LOCKED, t(QnaMessages.ANSWERS_LOCKED_MSG,
                    "الإجابات مقفلة لهذا السؤال.", "وەڵامەکان بۆ ئەم پرسیارە قفڵ کراون.", "Bersiv ji bo vê pirsê hatine qefilandin.")),
            Map.entry(QnaMessages.QNA_REPLY_REACTIONS_DISABLED, t(QnaMessages.QNA_REPLY_REACTIONS_DISABLED_MSG,
                    "لا يمكن التفاعل مع الردود.", "وەڵامدانەوەکان ناتوانرێت کاردانەوەیان لەسەر بکرێت.", "Bersiv nikarin reaksiyonê bistînin.")),
            Map.entry(QnaMessages.COVER_NOT_IMAGE, t(QnaMessages.COVER_NOT_IMAGE_MSG,
                    "يجب أن يكون الغلاف صورة.", "بەرگ دەبێت وێنە بێت.", "Bergê divê wêne be.")),
            Map.entry(QnaMessages.COVER_TOO_LARGE, t(QnaMessages.COVER_TOO_LARGE_MSG,
                    "صورة الغلاف أكبر من ١٠ ميغابايت.", "وێنەی بەرگ لە ١٠ مێگابایت گەورەترە.", "Wêneya bergê ji 10 MB mezintir e.")),
            Map.entry(QnaMessages.MEDIA_NOT_READY, t("The image is still being prepared. Try again in a moment.",
                    "الصورة قيد التجهيز. حاول بعد لحظات.", "وێنەکە هێشتا ئامادە دەکرێت. کەمێکی تر هەوڵبدەرەوە.", "Wêne hê tê amadekirin. Piştî demekê dîsa biceribîne.")));

    /** ANSWER_LIMIT_REACHED templates — {@code %s} is the cap. */
    static final Map<String, String> LIMIT_TEMPLATE = t(QnaMessages.ANSWER_LIMIT_REACHED_MSG,
            "تم بلوغ الحد الأقصى لعدد الإجابات (%s).", "گەیشتە زۆرترین ژمارەی وەڵامەکان (%s).", "Gihîşt hejmara herî zêde ya bersivan (%s).");

    static final Map<String, Map<String, String>> BY_MESSAGE = Map.ofEntries(
            Map.entry(QnaMessages.EMPTY_TITLE_MSG, t(QnaMessages.EMPTY_TITLE_MSG,
                    "لا يمكن أن يكون عنوان السؤال فارغًا.", "ناونیشانی پرسیار نابێت بەتاڵ بێت.", "Sernavê pirsê nabe vala be.")),
            Map.entry(QnaMessages.EMPTY_BODY_MSG, t(QnaMessages.EMPTY_BODY_MSG,
                    "لا يمكن أن يكون نص السؤال فارغًا.", "تێکستی پرسیار نابێت بەتاڵ بێت.", "Nivîsa pirsê nabe vala be.")),
            Map.entry(QnaMessages.EMPTY_ANSWER_MSG, t(QnaMessages.EMPTY_ANSWER_MSG,
                    "لا يمكن أن تكون الإجابة فارغة.", "وەڵام نابێت بەتاڵ بێت.", "Bersiv nabe vala be.")),
            Map.entry(QnaMessages.EDIT_OWN_QUESTION_MSG, t(QnaMessages.EDIT_OWN_QUESTION_MSG,
                    "يمكنك تعديل سؤالك فقط.", "تەنها دەتوانیت پرسیارەکەی خۆت دەستکاری بکەیت.", "Tu tenê dikarî pirsa xwe biguherînî.")),
            Map.entry(QnaMessages.DELETE_OWN_QUESTION_MSG, t(QnaMessages.DELETE_OWN_QUESTION_MSG,
                    "يمكنك حذف سؤالك فقط.", "تەنها دەتوانیت پرسیارەکەی خۆت بسڕیتەوە.", "Tu tenê dikarî pirsa xwe jê bibî.")),
            Map.entry(QnaMessages.EDIT_OWN_ANSWER_MSG, t(QnaMessages.EDIT_OWN_ANSWER_MSG,
                    "يمكنك تعديل إجابتك فقط.", "تەنها دەتوانیت وەڵامی خۆت دەستکاری بکەیت.", "Tu tenê dikarî bersiva xwe biguherînî.")),
            Map.entry(QnaMessages.DELETE_OWN_ANSWER_MSG, t(QnaMessages.DELETE_OWN_ANSWER_MSG,
                    "يمكنك حذف إجابتك أو الإجابات على سؤالك فقط.", "تەنها دەتوانیت وەڵامی خۆت یان وەڵامەکانی سەر پرسیارەکەی خۆت بسڕیتەوە.",
                    "Tu tenê dikarî bersiva xwe an bersivên li ser pirsa xwe jê bibî.")),
            Map.entry(QnaMessages.CLOSE_QUESTION_FORBIDDEN_MSG, t(QnaMessages.CLOSE_QUESTION_FORBIDDEN_MSG,
                    "لا يمكنك إغلاق هذا السؤال.", "ناتوانیت ئەم پرسیارە دابخەیت.", "Tu nikarî vê pirsê bigirî.")),
            Map.entry(QnaMessages.REOPEN_QUESTION_FORBIDDEN_MSG, t(QnaMessages.REOPEN_QUESTION_FORBIDDEN_MSG,
                    "لا يمكنك إعادة فتح هذا السؤال.", "ناتوانیت ئەم پرسیارە دووبارە بکەیتەوە.", "Tu nikarî vê pirsê dîsa vekî.")),
            Map.entry(QnaMessages.ARCHIVE_QUESTION_FORBIDDEN_MSG, t(QnaMessages.ARCHIVE_QUESTION_FORBIDDEN_MSG,
                    "لا يمكنك أرشفة هذا السؤال.", "ناتوانیت ئەم پرسیارە ئەرشیف بکەیت.", "Tu nikarî vê pirsê arşîv bikî.")),
            Map.entry(QnaMessages.LOCK_ANSWERS_AUTHOR_ONLY_MSG, t(QnaMessages.LOCK_ANSWERS_AUTHOR_ONLY_MSG,
                    "يمكن لصاحب السؤال وحده قفل الإجابات.", "تەنها خاوەنی پرسیارەکە دەتوانێت وەڵامەکان قفڵ بکات.", "Tenê xwediyê pirsê dikare bersivan qefil bike.")),
            Map.entry(QnaMessages.UNLOCK_ANSWERS_AUTHOR_ONLY_MSG, t(QnaMessages.UNLOCK_ANSWERS_AUTHOR_ONLY_MSG,
                    "يمكن لصاحب السؤال وحده فتح قفل الإجابات.", "تەنها خاوەنی پرسیارەکە دەتوانێت قفڵی وەڵامەکان بکاتەوە.", "Tenê xwediyê pirsê dikare qefla bersivan veke.")),
            Map.entry(QnaMessages.ANSWER_LIMIT_AUTHOR_ONLY_MSG, t(QnaMessages.ANSWER_LIMIT_AUTHOR_ONLY_MSG,
                    "يمكن لصاحب السؤال وحده تحديد الحد الأقصى للإجابات.", "تەنها خاوەنی پرسیارەکە دەتوانێت سنووری وەڵامەکان دابنێت.", "Tenê xwediyê pirsê dikare sînorê bersivan destnîşan bike.")),
            Map.entry(QnaMessages.ATTACHMENT_UPLOAD_OWN_ANSWER_MSG, t(QnaMessages.ATTACHMENT_UPLOAD_OWN_ANSWER_MSG,
                    "يمكنك رفع المرفقات إلى إجابتك فقط.", "تەنها دەتوانیت هاوپێچ بۆ وەڵامی خۆت باربکەیت.", "Tu tenê dikarî pêvekan li bersiva xwe bar bikî.")),
            Map.entry(QnaMessages.ATTACHMENT_EDIT_OWN_ANSWER_MSG, t(QnaMessages.ATTACHMENT_EDIT_OWN_ANSWER_MSG,
                    "يمكنك تعديل المرفقات في إجابتك فقط.", "تەنها دەتوانیت هاوپێچەکانی وەڵامی خۆت دەستکاری بکەیت.", "Tu tenê dikarî pêvekên bersiva xwe biguherînî.")),
            Map.entry(QnaMessages.ATTACHMENT_DELETE_OWN_ANSWER_MSG, t(QnaMessages.ATTACHMENT_DELETE_OWN_ANSWER_MSG,
                    "يمكنك حذف المرفقات من إجابتك فقط.", "تەنها دەتوانیت هاوپێچەکانی وەڵامی خۆت بسڕیتەوە.", "Tu tenê dikarî pêvekên bersiva xwe jê bibî.")),
            Map.entry(QnaMessages.SOURCE_ADD_OWN_ANSWER_MSG, t(QnaMessages.SOURCE_ADD_OWN_ANSWER_MSG,
                    "يمكنك إضافة مصادر إلى إجابتك فقط.", "تەنها دەتوانیت سەرچاوە بۆ وەڵامی خۆت زیاد بکەیت.", "Tu tenê dikarî çavkaniyan li bersiva xwe zêde bikî.")),
            Map.entry(QnaMessages.SOURCE_FILE_OWN_ANSWER_MSG, t(QnaMessages.SOURCE_FILE_OWN_ANSWER_MSG,
                    "يمكنك إرفاق ملفات بمصادر إجابتك فقط.", "تەنها دەتوانیت فایل بە سەرچاوەکانی وەڵامی خۆتەوە ببەستیتەوە.", "Tu tenê dikarî pelan bi çavkaniyên bersiva xwe ve girê bidî.")),
            Map.entry(QnaMessages.SOURCE_EDIT_OWN_ANSWER_MSG, t(QnaMessages.SOURCE_EDIT_OWN_ANSWER_MSG,
                    "يمكنك تعديل مصادر إجابتك فقط.", "تەنها دەتوانیت سەرچاوەکانی وەڵامی خۆت دەستکاری بکەیت.", "Tu tenê dikarî çavkaniyên bersiva xwe biguherînî.")),
            Map.entry(QnaMessages.SOURCE_DELETE_OWN_ANSWER_MSG, t(QnaMessages.SOURCE_DELETE_OWN_ANSWER_MSG,
                    "يمكنك حذف مصادر إجابتك فقط.", "تەنها دەتوانیت سەرچاوەکانی وەڵامی خۆت بسڕیتەوە.", "Tu tenê dikarî çavkaniyên bersiva xwe jê bibî.")));

    @Override
    public Optional<String> localize(AppException ex, HttpServletRequest request) {
        if (ex == null) return Optional.empty();
        String code = ex.getErrorCode();
        if (QnaMessages.ANSWER_LIMIT_REACHED.equals(code)) {
            Matcher m = ex.getMessage() == null ? null : LIMIT.matcher(ex.getMessage());
            if (m == null || !m.find()) return Optional.empty();
            String lang = ErrorLanguage.of(request);
            String template = lang.equals("en") ? null : LIMIT_TEMPLATE.get(lang);       // English goes out as thrown
            return template == null ? Optional.empty() : Optional.of(template.formatted(m.group(1)));
        }
        Optional<String> byCode = ErrorLanguage.pick(BY_CODE, code, request);
        if (byCode.isPresent()) return byCode;
        return ErrorLanguage.pick(BY_MESSAGE, ex.getMessage(), request);
    }
}
