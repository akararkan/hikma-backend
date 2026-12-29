package ak.dev.nibras.app.common.exception;

import jakarta.servlet.http.HttpServletRequest;

import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * Which of the four app languages ({@code en}, {@code ar}, {@code ckb} Sorani, {@code kmr} Kurmanji) a request wants:
 * {@code X-App-Language}, then {@code ?lang=}, then {@code Accept-Language}; anything else is English. Shared by the
 * {@link ErrorMessageLocalizer}s so they all resolve the language the same way. The Arabic, Sorani and Kurmanji texts
 * that use it are DRAFTS pending native review (docs/qna/QNA_V2.md §6, docs/security/RBAC.md §10).
 */
public final class ErrorLanguage {

    private ErrorLanguage() {}

    public static String of(HttpServletRequest request) {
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

    /** The four-language text map every localizer table uses. */
    public static Map<String, String> t(String en, String ar, String ckb, String kmr) {
        return Map.of("en", en, "ar", ar, "ckb", ckb, "kmr", kmr);
    }

    /**
     * {@code texts.get(key)} in the request's language, or empty when the key or language has no entry. English is the source
     * text the server throws, so for {@code en} this is always empty and the message goes out exactly as thrown (including any
     * detail the throw site added, like a media id).
     */
    public static Optional<String> pick(Map<String, Map<String, String>> texts, String key, HttpServletRequest request) {
        String lang = of(request);
        if (lang.equals("en")) return Optional.empty();
        Map<String, String> m = key == null ? null : texts.get(key);
        return m == null ? Optional.empty() : Optional.ofNullable(m.get(lang));
    }
}
