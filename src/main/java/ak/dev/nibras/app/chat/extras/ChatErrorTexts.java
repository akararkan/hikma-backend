package ak.dev.nibras.app.chat.extras;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The user-facing chat / group error texts in the four supported languages (BF1, spec §2.5 "localized message",
 * §13.1 languages).
 *
 * <p><b>NEEDS NATIVE PROOFREADING.</b> Every Arabic, Sorani (Central Kurdish, Arabic script) and Kurmanji (Latin,
 * Hawar) line here is a DRAFT written by the implementation — not reviewed by a native speaker, not checked against
 * the project's terminology glossary or the Kurdish Academy standard. Clients should key on {@code errorCode} and
 * {@code details.i18nKey}; this text is the fallback a client shows when it has no string of its own.</p>
 *
 * <p>Matching is by the English text with every number replaced by {@code #}; the numbers are put back, in order,
 * into the translation's {@code #} slots. So "You can send up to 10 attachments at once." matches the template
 * "You can send up to # attachments at once." whatever the configured limit is.</p>
 */
public final class ChatErrorTexts {

    private ChatErrorTexts() { }

    /** Supported languages; anything else falls back to English (= the untouched message). */
    public static final List<String> LANGUAGES = List.of("en", "ar", "ckb", "kmr");

    private static final Pattern NUMBER = Pattern.compile("\\d+(?:\\.\\d+)?");
    private static final Map<String, String[]> TEXT = new HashMap<>();
    /** errorCode → translations, for messages whose English text varies (rate limits). */
    private static final Map<String, String[]> BY_CODE = new HashMap<>();

    private static void t(String en, String ar, String ckb, String kmr) {
        TEXT.put(key(en), new String[] {ar, ckb, kmr});
    }

    static {
        // ── membership / permission ─────────────────────────────────────────
        t("You are not a member of this conversation.", "أنت لست عضوًا في هذه المحادثة.", "تۆ ئەندامی ئەم گفتوگۆیە نیت.", "Tu ne endamê vê axaftinê yî.");
        t("You are not an active member of this conversation.", "أنت لست عضوًا نشطًا في هذه المحادثة.", "تۆ ئەندامێکی چالاکی ئەم گفتوگۆیە نیت.", "Tu ne endamekî çalak ê vê axaftinê yî.");
        t("You are not a member.", "أنت لست عضوًا.", "تۆ ئەندام نیت.", "Tu ne endam î.");
        t("You are restricted from posting here.", "أنت ممنوع من النشر هنا.", "تۆ لێرە ڕێگەت پێنەدراوە بنووسیت.", "Destûra te tune ku li vir binivîsî.");
        t("You are restricted from interacting here.", "أنت ممنوع من التفاعل هنا.", "تۆ لێرە ڕێگەت پێنەدراوە کارلێک بکەیت.", "Destûra te tune ku li vir tevlî bibî.");
        t("Only admins can send messages here.", "يمكن للمشرفين فقط إرسال الرسائل هنا.", "تەنها بەڕێوەبەران دەتوانن لێرە نامە بنێرن.", "Tenê rêveber dikarin li vir peyaman bişînin.");
        t("This interaction is not allowed.", "هذا التفاعل غير مسموح.", "ئەم کارلێکە ڕێگەپێدراو نییە.", "Ev tevlêbûn ne destûr e.");
        t("You've reached the limit before this request is accepted.", "لقد بلغت الحد المسموح قبل قبول هذا الطلب.", "گەیشتیتە سنوور پێش ئەوەی ئەم داواکارییە وەربگیرێت.", "Tu gihîştî sînorê berî ku ev daxwaz were pejirandin.");
        t("You cannot start a conversation with yourself.", "لا يمكنك بدء محادثة مع نفسك.", "ناتوانیت گفتوگۆ لەگەڵ خۆت دەست پێ بکەیت.", "Tu nikarî bi xwe re axaftinekê dest pê bikî.");
        t("This request is not addressed to you.", "هذا الطلب غير موجه إليك.", "ئەم داواکارییە ئاراستەی تۆ نەکراوە.", "Ev daxwaz ne ji te re ye.");

        // ── groups ──────────────────────────────────────────────────────────
        t("A group requires a title.", "تتطلب المجموعة عنوانًا.", "گرووپ پێویستی بە ناونیشانە.", "Kom sernavekî hewce dike.");
        t("A group can start with at most # members.", "يمكن أن تبدأ المجموعة بـ # عضوًا كحد أقصى.", "گرووپ دەتوانێت بە زۆرترین # ئەندام دەست پێ بکات.", "Kom dikare bi herî zêde # endaman dest pê bike.");
        t("This action applies only to group conversations.", "ينطبق هذا الإجراء على محادثات المجموعات فقط.", "ئەم کردارە تەنها بۆ گفتوگۆی گرووپە.", "Ev çalakî tenê ji bo axaftinên komê ye.");
        t("This action only applies to group conversations.", "ينطبق هذا الإجراء على محادثات المجموعات فقط.", "ئەم کردارە تەنها بۆ گفتوگۆی گرووپە.", "Ev çalakî tenê ji bo axaftinên komê ye.");
        t("You cannot edit this group's info.", "لا يمكنك تعديل معلومات هذه المجموعة.", "ناتوانیت زانیاری ئەم گرووپە دەستکاری بکەیت.", "Tu nikarî agahiyên vê komê biguherînî.");
        t("You cannot change this group's settings.", "لا يمكنك تغيير إعدادات هذه المجموعة.", "ناتوانیت ڕێکخستنەکانی ئەم گرووپە بگۆڕیت.", "Tu nikarî mîhengên vê komê biguherînî.");
        t("You cannot add members to this group.", "لا يمكنك إضافة أعضاء إلى هذه المجموعة.", "ناتوانیت ئەندام بۆ ئەم گرووپە زیاد بکەیت.", "Tu nikarî endaman li vê komê zêde bikî.");
        t("Only admins can add members to this group.", "يمكن للمشرفين فقط إضافة أعضاء إلى هذه المجموعة.", "تەنها بەڕێوەبەران دەتوانن ئەندام بۆ ئەم گرووپە زیاد بکەن.", "Tenê rêveber dikarin endaman li vê komê zêde bikin.");
        t("Only admins can do that.", "يمكن للمشرفين فقط القيام بذلك.", "تەنها بەڕێوەبەران دەتوانن ئەوە بکەن.", "Tenê rêveber dikarin wê bikin.");
        t("Admins cannot act on other admins or the owner.", "لا يمكن للمشرفين اتخاذ إجراء بحق مشرفين آخرين أو المالك.", "بەڕێوەبەران ناتوانن کردار لەسەر بەڕێوەبەرانی تر یان خاوەن بکەن.", "Rêveber nikarin li ser rêveberên din an xwedî tevbigerin.");
        t("The owner cannot be removed.", "لا يمكن إزالة المالك.", "خاوەن ناتوانرێت لابرێت.", "Xwedî nayê derxistin.");
        t("The group owner cannot be removed.", "لا يمكن إزالة مالك المجموعة.", "خاوەنی گرووپ ناتوانرێت لابرێت.", "Xwediyê komê nayê derxistin.");
        t("You cannot remove this member.", "لا يمكنك إزالة هذا العضو.", "ناتوانیت ئەم ئەندامە لابەیت.", "Tu nikarî vî endamî derxî.");
        t("The owner's role cannot be changed.", "لا يمكن تغيير دور المالك.", "ڕۆڵی خاوەن ناگۆڕدرێت.", "Rola xwedî nayê guherandin.");
        t("You cannot change this member's role.", "لا يمكنك تغيير دور هذا العضو.", "ناتوانیت ڕۆڵی ئەم ئەندامە بگۆڕیت.", "Tu nikarî rola vî endamî biguherînî.");
        t("The owner cannot be restricted.", "لا يمكن تقييد المالك.", "خاوەن ناتوانرێت سنووردار بکرێت.", "Xwedî nayê sînordarkirin.");
        t("You cannot restrict this member.", "لا يمكنك تقييد هذا العضو.", "ناتوانیت ئەم ئەندامە سنووردار بکەیت.", "Tu nikarî vî endamî sînordar bikî.");
        t("Transfer ownership before leaving, or delete the group.", "انقل الملكية قبل المغادرة، أو احذف المجموعة.", "پێش جێهێشتن خاوەندارێتی بگوازەرەوە، یان گرووپەکە بسڕەوە.", "Berî derketinê xwedîtiyê veguhezîne, an komê jê bibe.");
        t("Only the owner can transfer ownership.", "يمكن للمالك فقط نقل الملكية.", "تەنها خاوەن دەتوانێت خاوەندارێتی بگوازێتەوە.", "Tenê xwedî dikare xwedîtiyê veguhezîne.");
        t("The chosen new owner is not an active member.", "المالك الجديد المختار ليس عضوًا نشطًا.", "خاوەنە نوێ هەڵبژێردراوەکە ئەندامێکی چالاک نییە.", "Xwediyê nû yê hilbijartî ne endamekî çalak e.");
        t("This invite link is invalid or has expired.", "رابط الدعوة هذا غير صالح أو منتهي الصلاحية.", "ئەم بەستەری بانگهێشتە نادروستە یان بەسەرچووە.", "Ev girêdana vexwendinê nederbasdar e an dema wê qediyaye.");
        t("You cannot manage invite links here.", "لا يمكنك إدارة روابط الدعوة هنا.", "ناتوانیت لێرە بەستەرەکانی بانگهێشت بەڕێوە ببەیت.", "Tu nikarî li vir girêdanên vexwendinê birêve bibî.");
        t("This group is full.", "هذه المجموعة ممتلئة.", "ئەم گرووپە پڕە.", "Ev kom tije ye.");
        t("This invitation is no longer valid.", "هذه الدعوة لم تعد صالحة.", "ئەم بانگهێشتە چیتر دروست نییە.", "Ev vexwendin êdî ne derbasdar e.");
        t("This person is banned from the group.", "هذا الشخص محظور من المجموعة.", "ئەم کەسە لە گرووپەکە قەدەغە کراوە.", "Ev kes ji komê hatiye qedexekirin.");
        t("The group name must be # to # characters.", "يجب أن يتكون اسم المجموعة من # إلى # حرفًا.", "ناوی گرووپ دەبێت # بۆ # پیت بێت.", "Navê komê divê ji # heta # tîpan be.");
        t("The group description can be at most # characters.", "يمكن أن يكون وصف المجموعة # حرفًا كحد أقصى.", "وەسفی گرووپ دەتوانێت زۆرترین # پیت بێت.", "Danasîna komê herî zêde dikare # tîp be.");
        t("You can read this group but not post in it.", "يمكنك قراءة هذه المجموعة لكن لا يمكنك النشر فيها.", "دەتوانیت ئەم گرووپە بخوێنیتەوە بەڵام ناتوانیت تێیدا بنووسیت.", "Tu dikarî vê komê bixwînî lê nikarî tê de binivîsî.");
        t("Only admins can send messages in this group.", "يمكن للمشرفين فقط إرسال الرسائل في هذه المجموعة.", "تەنها بەڕێوەبەران دەتوانن لەم گرووپەدا نامە بنێرن.", "Tenê rêveber dikarin di vê komê de peyaman bişînin.");
        t("Only admins can send photos, videos, voice messages and files in this group.", "يمكن للمشرفين فقط إرسال الصور ومقاطع الفيديو والرسائل الصوتية والملفات في هذه المجموعة.", "تەنها بەڕێوەبەران دەتوانن لەم گرووپەدا وێنە، ڤیدیۆ، نامەی دەنگی و فایل بنێرن.", "Tenê rêveber dikarin di vê komê de wêne, vîdyo, peyamên dengî û pelan bişînin.");
        t("Only admins can send links in this group.", "يمكن للمشرفين فقط إرسال الروابط في هذه المجموعة.", "تەنها بەڕێوەبەران دەتوانن لەم گرووپەدا بەستەر بنێرن.", "Tenê rêveber dikarin di vê komê de girêdanan bişînin.");
        t("Only admins can create polls in this group.", "يمكن للمشرفين فقط إنشاء استطلاعات في هذه المجموعة.", "تەنها بەڕێوەبەران دەتوانن لەم گرووپەدا ڕاپرسی دروست بکەن.", "Tenê rêveber dikarin di vê komê de anketan çêbikin.");
        t("New members can't send links or media yet. Please try again a little later.", "لا يمكن للأعضاء الجدد إرسال الروابط أو الوسائط بعد. يرجى المحاولة بعد قليل.", "ئەندامانی نوێ هێشتا ناتوانن بەستەر یان میدیا بنێرن. تکایە کەمێکی تر هەوڵ بدەرەوە.", "Endamên nû hîn nikarin girêdan an medyayê bişînin. Ji kerema xwe piştî demekê dîsa biceribîne.");
        t("Only admins can mention everyone.", "يمكن للمشرفين فقط الإشارة إلى الجميع.", "تەنها بەڕێوەبەران دەتوانن ئاماژە بە هەمووان بکەن.", "Tenê rêveber dikarin behsa her kesî bikin.");
        t("Only the sender can see message info.", "يمكن للمرسل فقط رؤية معلومات الرسالة.", "تەنها نێرەر دەتوانێت زانیاری نامە ببینێت.", "Tenê şandiyar dikare agahiyên peyamê bibîne.");
        t("You can forward to at most # chats at once.", "يمكنك إعادة التوجيه إلى # محادثات كحد أقصى في المرة الواحدة.", "دەتوانیت لە یەک جاردا بۆ زۆرترین # گفتوگۆ بینێریتەوە.", "Tu dikarî bi carekê herî zêde ji # axaftinan re bişînî.");

        // ── messages, pins, polls ───────────────────────────────────────────
        t("Provide a body and/or at least one file.", "أدخل نصًا و/أو ملفًا واحدًا على الأقل.", "دەقێک یان لانیکەم یەک فایل دابنێ.", "Nivîsek û/an herî kêm pelek binivîse.");
        t("Cannot edit a deleted message.", "لا يمكن تعديل رسالة محذوفة.", "نامەی سڕاوە ناتوانرێت دەستکاری بکرێت.", "Peyameke jêbirî nayê guherandin.");
        t("System messages cannot be edited.", "لا يمكن تعديل رسائل النظام.", "نامەکانی سیستەم ناتوانرێن دەستکاری بکرێن.", "Peyamên pergalê nayên guherandin.");
        t("You can only edit your own messages.", "يمكنك تعديل رسائلك فقط.", "تەنها دەتوانیت نامەکانی خۆت دەستکاری بکەیت.", "Tu tenê dikarî peyamên xwe biguherînî.");
        t("You cannot delete this message.", "لا يمكنك حذف هذه الرسالة.", "ناتوانیت ئەم نامەیە بسڕیتەوە.", "Tu nikarî vê peyamê jê bibî.");
        t("Messages can only be edited for # minutes after they are sent.", "يمكن تعديل الرسائل خلال # دقيقة فقط بعد إرسالها.", "نامەکان تەنها تا # خولەک دوای ناردن دەتوانرێن دەستکاری بکرێن.", "Peyam tenê dikarin heta # deqeyan piştî şandinê werin guherandin.");
        t("You can delete a message for everyone only within # hours. You can still delete it for yourself.", "يمكنك حذف الرسالة للجميع خلال # ساعة فقط. لا يزال بإمكانك حذفها لنفسك.", "تەنها لە ماوەی # کاتژمێردا دەتوانیت نامە بۆ هەمووان بسڕیتەوە. هێشتا دەتوانیت بۆ خۆت بیسڕیتەوە.", "Tu tenê di nav # saetan de dikarî peyamê ji bo her kesî jê bibî. Tu hîn dikarî wê ji bo xwe jê bibî.");
        t("You cannot pin messages in this group.", "لا يمكنك تثبيت الرسائل في هذه المجموعة.", "ناتوانیت لەم گرووپەدا نامە جێگیر بکەیت.", "Tu nikarî di vê komê de peyaman bi derzî bikî.");
        t("Choose a pin duration of # hours, # days, # days or until unpinned.", "اختر مدة التثبيت: # ساعة أو # أيام أو # يومًا أو حتى إلغاء التثبيت.", "ماوەی جێگیرکردن هەڵبژێرە: # کاتژمێر، # ڕۆژ، # ڕۆژ یان تا لابردنی.", "Demeke bi derzîkirinê hilbijêre: # saet, # roj, # roj an heta ku were rakirin.");
        t("Choose off, # hours, # days or # days.", "اختر: إيقاف أو # ساعة أو # أيام أو # يومًا.", "هەڵبژێرە: کوژاوە، # کاتژمێر، # ڕۆژ یان # ڕۆژ.", "Hilbijêre: girtî, # saet, # roj an # roj.");
        t("This poll is closed.", "هذا الاستطلاع مغلق.", "ئەم ڕاپرسییە داخراوە.", "Ev anket girtî ye.");
        t("This poll allows only one answer.", "يسمح هذا الاستطلاع بإجابة واحدة فقط.", "ئەم ڕاپرسییە تەنها ڕێگە بە یەک وەڵام دەدات.", "Ev anket tenê destûrê dide bersivekê.");
        t("Quiz answers are final.", "إجابات الاختبار نهائية.", "وەڵامەکانی تاقیکردنەوە کۆتاین.", "Bersivên quîzê dawî ne.");
        t("You cannot close this poll.", "لا يمكنك إغلاق هذا الاستطلاع.", "ناتوانیت ئەم ڕاپرسییە دابخەیت.", "Tu nikarî vê anketê bigirî.");
        t("This message is not a poll.", "هذه الرسالة ليست استطلاعًا.", "ئەم نامەیە ڕاپرسی نییە.", "Ev peyam ne anket e.");
        t("This poll is anonymous.", "هذا الاستطلاع مجهول الهوية.", "ئەم ڕاپرسییە بێناوە.", "Ev anket bênav e.");
        t("A poll needs # to # options.", "يحتاج الاستطلاع إلى # إلى # خيارات.", "ڕاپرسی پێویستی بە # بۆ # هەڵبژاردەیە.", "Anket # heta # vebijarkan hewce dike.");
        t("A poll can close between # minute and # days from now.", "يمكن إغلاق الاستطلاع بعد # دقيقة إلى # يومًا من الآن.", "ڕاپرسی دەتوانێت لە نێوان # خولەک و # ڕۆژ لە ئێستاوە دابخرێت.", "Anket dikare di navbera # deqe û # rojan de ji niha ve were girtin.");
        t("This scheduled message is not yours.", "هذه الرسالة المجدولة ليست لك.", "ئەم نامە خشتەکراوە هی تۆ نییە.", "Ev peyama plankirî ne ya te ye.");
        t("scheduledAt must be in the future.", "يجب أن يكون وقت الجدولة في المستقبل.", "کاتی خشتەکردن دەبێت لە داهاتوودا بێت.", "Dema plankirinê divê di pêşerojê de be.");

        // ── attachments, voice ──────────────────────────────────────────────
        t("An attachment is not ready to send.", "أحد المرفقات غير جاهز للإرسال.", "یەکێک لە هاوپێچەکان ئامادەی ناردن نییە.", "Pêvekek hîn ne amade ye ku were şandin.");
        t("Upload this file again.", "ارفع هذا الملف مرة أخرى.", "ئەم فایلە دووبارە بار بکەرەوە.", "Vî pelî dîsa bar bike.");
        t("Upload the file first, then send it.", "ارفع الملف أولًا ثم أرسله.", "سەرەتا فایلەکە بار بکە، پاشان بینێرە.", "Pêşî pelê bar bike, paşê bişîne.");
        t("The caption is too long (max # characters).", "التعليق طويل جدًا (الحد الأقصى # حرفًا).", "ڕوونکردنەوەکە زۆر درێژە (زۆرترین # پیت).", "Binnivîs pir dirêj e (herî zêde # tîp).");
        t("You can send up to # attachments at once.", "يمكنك إرسال ما يصل إلى # مرفقات في المرة الواحدة.", "دەتوانیت لە یەک جاردا تا # هاوپێچ بنێریت.", "Tu dikarî bi carekê heta # pêvekan bişînî.");
        t("You can send up to # photos at once.", "يمكنك إرسال ما يصل إلى # صور في المرة الواحدة.", "دەتوانیت لە یەک جاردا تا # وێنە بنێریت.", "Tu dikarî bi carekê heta # wêneyan bişînî.");
        t("This file type can't be sent.", "لا يمكن إرسال هذا النوع من الملفات.", "ئەم جۆرە فایلە ناتوانرێت بنێردرێت.", "Ev cureyê pelê nayê şandin.");
        t("This file is too large. The maximum size is # MB.", "هذا الملف كبير جدًا. الحد الأقصى للحجم هو # ميغابايت.", "ئەم فایلە زۆر گەورەیە. زۆرترین قەبارە # مێگابایتە.", "Ev pel pir mezin e. Mezinahiya herî zêde # MB ye.");
        t("The recording is longer than # minutes.", "التسجيل أطول من # دقيقة.", "تۆمارەکە لە # خولەک درێژترە.", "Tomar ji # deqeyan dirêjtir e.");
        t("Your daily upload limit has been reached.", "لقد بلغت الحد اليومي للرفع.", "گەیشتیتە سنووری ڕۆژانەی بارکردن.", "Tu gihîştî sînorê barkirinê yê rojane.");
        t("This attachment cannot be changed right now.", "لا يمكن تغيير هذا المرفق الآن.", "ئەم هاوپێچە ئێستا ناتوانرێت بگۆڕدرێت.", "Ev pêvek niha nayê guherandin.");
        t("This file was deleted.", "تم حذف هذا الملف.", "ئەم فایلە سڕاوەتەوە.", "Ev pel hatiye jêbirin.");
        t("This file is no longer available.", "هذا الملف لم يعد متاحًا.", "ئەم فایلە چیتر بەردەست نییە.", "Ev pel êdî ne berdest e.");
        t("This feature is not available right now.", "هذه الميزة غير متاحة حاليًا.", "ئەم تایبەتمەندییە ئێستا بەردەست نییە.", "Ev taybetmendî niha ne berdest e.");
        t("Link previews are off.", "معاينات الروابط متوقفة.", "پێشبینینی بەستەرەکان کوژاوەتەوە.", "Pêşdîtina girêdanan girtî ye.");

        // ── location ────────────────────────────────────────────────────────
        t("A location is required.", "الموقع مطلوب.", "شوێن پێویستە.", "Cih pêwîst e.");
        t("That location is not valid.", "هذا الموقع غير صالح.", "ئەو شوێنە دروست نییە.", "Ew cih ne derbasdar e.");
        t("A spoofed location can't be shared.", "لا يمكن مشاركة موقع مزيف.", "شوێنی ساختە ناتوانرێت هاوبەش بکرێت.", "Cihekî sexte nayê parvekirin.");
        t("Live location needs an accepted chat.", "يتطلب الموقع المباشر محادثة مقبولة.", "شوێنی ڕاستەوخۆ پێویستی بە گفتوگۆیەکی پەسەندکراوە.", "Cihê zindî axaftineke pejirandî hewce dike.");
        t("Live location is not available in groups this large.", "الموقع المباشر غير متاح في المجموعات بهذا الحجم.", "شوێنی ڕاستەوخۆ لە گرووپی ئەوەندە گەورەدا بەردەست نییە.", "Cihê zindî di komên ewqas mezin de ne berdest e.");
        t("Choose # minutes, # hour or # hours.", "اختر # دقيقة أو # ساعة أو # ساعات.", "# خولەک، # کاتژمێر یان # کاتژمێر هەڵبژێرە.", "# deqe, # saet an # saetan hilbijêre.");
        t("You are sharing your live location in too many chats.", "أنت تشارك موقعك المباشر في عدد كبير جدًا من المحادثات.", "تۆ شوێنی ڕاستەوخۆت لە گفتوگۆی زۆردا هاوبەش دەکەیت.", "Tu cihê xwe yê zindî di gelek axaftinan de parve dikî.");
        t("You are already sharing your live location here.", "أنت تشارك موقعك المباشر هنا بالفعل.", "تۆ پێشتر لێرە شوێنی ڕاستەوخۆت هاوبەش کردووە.", "Tu jixwe li vir cihê xwe yê zindî parve dikî.");
        t("Location updates are too frequent.", "تحديثات الموقع متكررة جدًا.", "نوێکردنەوەکانی شوێن زۆر بەخێران.", "Nûvekirinên cih pir zû bi zû ne.");
        t("This live location has ended.", "انتهى هذا الموقع المباشر.", "ئەم شوێنە ڕاستەوخۆیە کۆتایی هات.", "Ev cihê zindî qediya.");
        t("A live location can't be forwarded.", "لا يمكن إعادة توجيه الموقع المباشر.", "شوێنی ڕاستەوخۆ ناتوانرێت بنێردرێتەوە.", "Cihê zindî nayê veguhestin.");
        t("Start a live location from the share-location screen.", "ابدأ الموقع المباشر من شاشة مشاركة الموقع.", "شوێنی ڕاستەوخۆ لە پەڕەی هاوبەشکردنی شوێنەوە دەست پێ بکە.", "Cihê zindî ji ekrana parvekirina cih dest pê bike.");

        // ── BF1: view once ──────────────────────────────────────────────────
        t("Only one photo or voice message can be sent as view once.", "يمكن إرسال صورة واحدة أو رسالة صوتية واحدة فقط للعرض مرة واحدة.", "تەنها یەک وێنە یان یەک نامەی دەنگی دەتوانرێت وەک یەکجار بینین بنێردرێت.", "Tenê wêneyek an peyameke dengî dikare wekî yekcar-dîtin were şandin.");
        t("View-once messages can't be sent until the request is accepted.", "لا يمكن إرسال رسائل العرض لمرة واحدة حتى يتم قبول الطلب.", "نامەی یەکجار بینین ناتوانرێت بنێردرێت تا داواکارییەکە پەسەند نەکرێت.", "Peyamên yekcar-dîtin nayên şandin heta ku daxwaz neyê pejirandin.");
        t("You sent this view-once message; it can't be opened again.", "لقد أرسلت هذه الرسالة للعرض مرة واحدة؛ لا يمكن فتحها مرة أخرى.", "تۆ ئەم نامە یەکجار بینینەت ناردووە؛ ناتوانرێت دووبارە بکرێتەوە.", "Te ev peyama yekcar-dîtin şandiye; ew dîsa nayê vekirin.");
        t("This view-once message has expired.", "انتهت صلاحية رسالة العرض لمرة واحدة هذه.", "ئەم نامە یەکجار بینینە بەسەرچووە.", "Dema vê peyama yekcar-dîtin qediyaye.");
        t("You've already opened this view-once message.", "لقد فتحت رسالة العرض لمرة واحدة هذه من قبل.", "تۆ پێشتر ئەم نامە یەکجار بینینەت کردووەتەوە.", "Te berê ev peyama yekcar-dîtin vekiriye.");
        t("A view-once message can't be forwarded.", "لا يمكن إعادة توجيه رسالة العرض لمرة واحدة.", "نامەی یەکجار بینین ناتوانرێت بنێردرێتەوە.", "Peyama yekcar-dîtin nayê veguhestin.");
        t("Open this view-once message from the chat.", "افتح رسالة العرض لمرة واحدة هذه من المحادثة.", "ئەم نامە یەکجار بینینە لە گفتوگۆکەوە بکەرەوە.", "Vê peyama yekcar-dîtin ji axaftinê veke.");

        // ── BF1: saved messages, events, scheduled ──────────────────────────
        t("Saved messages are only for you.", "الرسائل المحفوظة لك وحدك.", "نامە پاشەکەوتکراوەکان تەنها بۆ تۆن.", "Peyamên tomarkirî tenê ji bo te ne.");
        t("This group has too many upcoming events.", "لدى هذه المجموعة عدد كبير جدًا من الأحداث القادمة.", "ئەم گرووپە ڕووداوی داهاتووی زۆری هەیە.", "Vê komê gelek bûyerên pêşeroj hene.");
        t("Only the organizer or an admin can change this event.", "يمكن للمنظم أو المشرف فقط تغيير هذا الحدث.", "تەنها ڕێکخەر یان بەڕێوەبەر دەتوانێت ئەم ڕووداوە بگۆڕێت.", "Tenê organîzator an rêveber dikare vê bûyerê biguherîne.");
        t("This event has been cancelled.", "تم إلغاء هذا الحدث.", "ئەم ڕووداوە هەڵوەشێنراوەتەوە.", "Ev bûyer hatiye betalkirin.");
        t("This event has already ended.", "انتهى هذا الحدث بالفعل.", "ئەم ڕووداوە پێشتر کۆتایی هاتووە.", "Ev bûyer jixwe qediyaye.");
        t("Choose a start time in the future.", "اختر وقت بدء في المستقبل.", "کاتی دەستپێکردن لە داهاتوودا هەڵبژێرە.", "Demeke destpêkê di pêşerojê de hilbijêre.");
        t("The end must be after the start.", "يجب أن تكون النهاية بعد البداية.", "کۆتایی دەبێت دوای دەستپێک بێت.", "Dawî divê piştî destpêkê be.");
        t("Events can be planned at most # days ahead.", "يمكن التخطيط للأحداث قبل # يومًا كحد أقصى.", "ڕووداوەکان دەتوانرێن زۆرترین # ڕۆژ پێشتر پلان بکرێن.", "Bûyer dikarin herî zêde # roj berê werin plankirin.");
        t("A meeting point needs a place.", "تحتاج نقطة الالتقاء إلى مكان.", "خاڵی کۆبوونەوە پێویستی بە شوێنێکە.", "Xala hevdîtinê cihekî hewce dike.");
        t("The event title is required (at most # characters).", "عنوان الحدث مطلوب (# حرفًا كحد أقصى).", "ناونیشانی ڕووداو پێویستە (زۆرترین # پیت).", "Sernavê bûyerê pêwîst e (herî zêde # tîp).");
        t("You have too many scheduled messages.", "لديك عدد كبير جدًا من الرسائل المجدولة.", "نامەی خشتەکراوی زۆرت هەیە.", "Gelek peyamên te yên plankirî hene.");
        t("Messages can be scheduled at most # days ahead.", "يمكن جدولة الرسائل قبل # يومًا كحد أقصى.", "نامەکان دەتوانرێن زۆرترین # ڕۆژ پێشتر خشتە بکرێن.", "Peyam dikarin herî zêde # roj berê werin plankirin.");

        // ── rate limits (the English text embeds an internal key, so match by code) ──
        BY_CODE.put("RATE_LIMITED", new String[] {
                "أنت تفعل ذلك كثيرًا. يرجى الانتظار قليلًا ثم المحاولة مجددًا.",
                "تۆ ئەوە زۆر دەکەیت. تکایە کەمێک چاوەڕێ بکە و دووبارە هەوڵ بدەرەوە.",
                "Tu vê pir caran dikî. Ji kerema xwe hinekî bisekine û dîsa biceribîne."});
    }

    /** English text the rate-limit translations stand for. */
    public static final String RATE_LIMITED_EN = "You're doing that too often. Please wait a moment and try again.";

    /** The translation of {@code english} into {@code lang}, or null when there is none (the caller keeps the English). */
    public static String translate(String english, String errorCode, String lang) {
        String l = normalise(lang);
        if ("en".equals(l)) {
            return "RATE_LIMITED".equals(errorCode) ? RATE_LIMITED_EN : null;
        }
        int idx = LANGUAGES.indexOf(l) - 1;
        if (idx < 0) return null;
        if (errorCode != null && BY_CODE.containsKey(errorCode)) return BY_CODE.get(errorCode)[idx];
        if (english == null) return null;
        String[] tr = TEXT.get(key(english));
        if (tr == null || tr[idx] == null) return null;
        return fill(tr[idx], numbers(english));
    }

    static String key(String english) {
        return NUMBER.matcher(english.trim()).replaceAll("#");
    }

    static List<String> numbers(String english) {
        List<String> out = new ArrayList<>();
        Matcher m = NUMBER.matcher(english);
        while (m.find()) out.add(m.group());
        return out;
    }

    static String fill(String template, List<String> nums) {
        StringBuilder sb = new StringBuilder();
        int n = 0;
        for (int i = 0; i < template.length(); i++) {
            char c = template.charAt(i);
            if (c == '#' && n < nums.size()) sb.append(nums.get(n++));
            else sb.append(c);
        }
        return sb.toString();
    }

    /**
     * {@code Accept-Language} / app language → en | ar | ckb | kmr. Sorani: {@code ckb}, {@code ku-arab}, {@code ku-iq},
     * {@code ku-ir}; Kurmanji: {@code kmr}, {@code ku}, {@code ku-latn}, {@code ku-tr}, {@code ku-sy}.
     */
    public static String normalise(String raw) {
        if (raw == null || raw.isBlank()) return "en";
        String v = raw.trim().toLowerCase(Locale.ROOT);
        int comma = v.indexOf(',');
        if (comma > 0) v = v.substring(0, comma);
        int semi = v.indexOf(';');
        if (semi > 0) v = v.substring(0, semi);
        v = v.replace('_', '-').trim();
        if (v.startsWith("ar")) return "ar";
        if (v.startsWith("ckb") || v.equals("ku-arab") || v.startsWith("ku-arab-") || v.equals("ku-iq") || v.equals("ku-ir")) return "ckb";
        if (v.startsWith("kmr") || v.equals("ku") || v.startsWith("ku-latn") || v.equals("ku-tr") || v.equals("ku-sy")) return "kmr";
        return v.startsWith("en") ? "en" : v;
    }

    /** How many English templates have translations (for tests and docs). */
    public static int size() { return TEXT.size(); }

    /** All English templates, for the strings sheet. */
    public static Map<String, String[]> all() { return Map.copyOf(TEXT); }
}
