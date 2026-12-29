package ak.dev.nibras.app.media.video;

import java.util.EnumMap;
import java.util.Locale;
import java.util.Map;

/**
 * User-facing texts of the video error contract in the four supported languages (spec §3.3).
 *
 * <p><b>NEEDS NATIVE REVIEW.</b> The {@code VIDEO_TOO_LARGE} drafts are the spec's own. The other Arabic lines are drafts
 * of this implementation; Sorani and Kurmanji have only the spec's {@code VIDEO_TOO_LARGE} text — every other
 * Sorani/Kurmanji message falls back to English until a proofreader supplies them (terminology glossary and the Kurdish
 * Academy standard for Sorani). Clients should key on {@code error.code} / {@code error.i18nKey}, not on this text.</p>
 */
public final class VideoMessages {

    private VideoMessages() { }

    private static final Map<VideoErrorCode, Map<String, String>> TEXT = new EnumMap<>(VideoErrorCode.class);

    static {
        put(VideoErrorCode.VIDEO_TOO_LARGE,
                "Video is too large. The maximum size is %s.",
                "حجم الفيديو كبير جدًا. الحد الأقصى هو %s.",
                "قەبارەی ڤیدیۆکە زۆر گەورەیە. زۆرترین قەبارە %s.",
                "Mezinahiya vîdyoyê pir mezin e. Mezinahiya herî zêde %s ye.");
        put(VideoErrorCode.SIZE_MISMATCH,
                "The uploaded video does not match its declared size. Please try again.",
                "حجم الفيديو المرفوع لا يطابق الحجم المُعلن. يرجى المحاولة مرة أخرى.", null, null);
        put(VideoErrorCode.UNSUPPORTED_FORMAT,
                "This video format is not supported.",
                "صيغة الفيديو هذه غير مدعومة.", null, null);
        put(VideoErrorCode.INVALID_VIDEO,
                "This file is not a valid video or is damaged.",
                "هذا الملف ليس فيديو صالحًا أو أنه تالف.", null, null);
        put(VideoErrorCode.DURATION_TOO_LONG,
                "This video is longer than the allowed duration.",
                "مدة هذا الفيديو أطول من المدة المسموحة.", null, null);
        put(VideoErrorCode.TARGET_UNREACHABLE,
                "This video cannot be made small enough without visibly reducing its quality. Try trimming it.",
                "لا يمكن تصغير هذا الفيديو بما يكفي دون خفض جودته بشكل ملحوظ. جرّب اقتطاعه.", null, null);
        put(VideoErrorCode.UPLOAD_MISSING,
                "The upload has not arrived yet.",
                "لم يصل الرفع بعد.", null, null);
        put(VideoErrorCode.RATE_LIMITED,
                "Too many attempts. Please wait before trying again.",
                "محاولات كثيرة. يرجى الانتظار قبل المحاولة مجددًا.", null, null);
    }

    private static void put(VideoErrorCode code, String en, String ar, String ckb, String kmr) {
        Map<String, String> m = new java.util.HashMap<>();
        m.put("en", en);
        if (ar != null) m.put("ar", ar);
        if (ckb != null) m.put("ckb", ckb);
        if (kmr != null) m.put("kmr", kmr);
        TEXT.put(code, m);
    }

    /** Text for {@code code} in {@code lang} (en / ar / ckb / kmr, with region tags tolerated), English fallback. */
    public static String text(VideoErrorCode code, String lang, Long maxBytes, String detail) {
        Map<String, String> m = TEXT.get(code);
        String key = normalise(lang);
        String t = m.getOrDefault(key, m.get("en"));
        if (t.contains("%s")) t = t.formatted(VideoLimits.humanMb(maxBytes == null ? VideoLimits.DEFAULT_MAX_BYTES : maxBytes));
        if (detail != null && !detail.isBlank() && code != VideoErrorCode.VIDEO_TOO_LARGE) t = t + " (" + detail + ")";
        return t;
    }

    static String normalise(String lang) {
        if (lang == null || lang.isBlank()) return "en";
        String l = lang.trim().toLowerCase(Locale.ROOT);
        int comma = l.indexOf(',');           // an Accept-Language header: take the first tag
        if (comma > 0) l = l.substring(0, comma);
        int semi = l.indexOf(';');
        if (semi > 0) l = l.substring(0, semi);
        int dash = l.indexOf('-');
        if (dash > 0) l = l.substring(0, dash);
        return switch (l) {
            case "ar" -> "ar";
            case "ckb", "ku-iq", "so" -> "ckb";       // Sorani
            case "kmr", "ku" -> "kmr";                // Kurmanji
            default -> "en";
        };
    }
}
