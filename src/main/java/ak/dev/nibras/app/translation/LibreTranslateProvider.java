package ak.dev.nibras.app.translation;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * A self-hosted LibreTranslate instance ({@code POST {base}/translate}). Text never leaves the owner's
 * infrastructure. Which target languages work depends on the models installed there ({@code languages} config).
 */
public class LibreTranslateProvider implements TranslationProvider {

    private static final Map<String, String> CODES = Map.of("ckb", "ckb", "kmr", "ku", "ar", "ar", "en", "en");

    private final TranslationProperties props;
    private final HttpTranslationSupport http;
    private final ObjectMapper json;

    public LibreTranslateProvider(TranslationProperties props, ObjectMapper json) {
        this.props = props; this.json = json; this.http = new HttpTranslationSupport(props);
    }

    @Override public String name() { return "libretranslate"; }

    @Override
    public boolean supports(String target) {
        return target != null && CODES.containsKey(target)
                && props.getLibre().getLanguages().stream().anyMatch(l -> l.trim().toLowerCase(Locale.ROOT).equals(target));
    }

    @Override
    public Translation translate(String text, String target) {
        if (!supports(target)) throw new TranslationException("TRANSLATION_LANGUAGE_UNSUPPORTED", "unsupported target", false);
        Map<String, Object> req = new LinkedHashMap<>();
        req.put("q", text);
        req.put("source", "auto");
        req.put("target", CODES.get(target));
        req.put("format", "text");
        String key = props.getLibre().getApiKey();
        if (key != null && !key.isBlank()) req.put("api_key", key);
        String body;
        try { body = json.writeValueAsString(req); }
        catch (Exception e) { throw new TranslationException("TRANSLATION_FAILED", "request encoding failed", false); }
        String base = props.getLibre().getBaseUrl().replaceAll("/+$", "");
        String out = http.post(base + "/translate", "application/json; charset=utf-8", body, null);
        try {
            JsonNode n = json.readTree(out);
            String translated = n.path("translatedText").asText(null);
            if (translated == null) throw new TranslationException("TRANSLATION_FAILED", "empty provider answer", true);
            String src = n.path("detectedLanguage").path("language").asText(null);
            return new Translation(translated, "ku".equals(src) ? "kmr" : src);
        } catch (TranslationException e) { throw e; }
        catch (Exception e) { throw new TranslationException("TRANSLATION_FAILED", "unreadable provider answer", true); }
    }
}
