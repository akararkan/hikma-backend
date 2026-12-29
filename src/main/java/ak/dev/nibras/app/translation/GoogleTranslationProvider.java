package ak.dev.nibras.app.translation;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.Map;
import java.util.Set;

/**
 * Google Cloud Translation v2 (Basic). Covers all four Nibras languages: Sorani is {@code ckb}, Kurmanji is Google's
 * {@code ku}. The key is sent as the {@code key} query parameter, as the v2 REST API expects.
 */
public class GoogleTranslationProvider implements TranslationProvider {

    static final Map<String, String> CODES = Map.of("ckb", "ckb", "kmr", "ku", "ar", "ar", "en", "en");
    private static final Map<String, String> BACK = Map.of("ckb", "ckb", "ku", "kmr", "ar", "ar", "en", "en");

    private final TranslationProperties props;
    private final HttpTranslationSupport http;
    private final ObjectMapper json;

    public GoogleTranslationProvider(TranslationProperties props, ObjectMapper json) {
        this.props = props; this.json = json; this.http = new HttpTranslationSupport(props);
    }

    @Override public String name() { return "google"; }

    @Override public boolean supports(String target) { return target != null && CODES.containsKey(target); }

    @Override
    public Translation translate(String text, String target) {
        if (!supports(target)) throw new TranslationException("TRANSLATION_LANGUAGE_UNSUPPORTED", "unsupported target", false);
        String url = props.getGoogle().getBaseUrl() + "?key=" + java.net.URLEncoder.encode(props.getGoogle().getApiKey(), java.nio.charset.StandardCharsets.UTF_8);
        String body;
        try {
            body = json.writeValueAsString(Map.of("q", text, "target", CODES.get(target), "format", "text"));
        } catch (Exception e) { throw new TranslationException("TRANSLATION_FAILED", "request encoding failed", false); }
        String out = http.post(url, "application/json; charset=utf-8", body, null);
        try {
            JsonNode t = json.readTree(out).path("data").path("translations").path(0);
            String translated = t.path("translatedText").asText(null);
            if (translated == null) throw new TranslationException("TRANSLATION_FAILED", "empty provider answer", true);
            String src = t.path("detectedSourceLanguage").asText(null);
            return new Translation(translated, src == null ? null : BACK.getOrDefault(src, src));
        } catch (TranslationException e) { throw e; }
        catch (Exception e) { throw new TranslationException("TRANSLATION_FAILED", "unreadable provider answer", true); }
    }

    static Set<String> languages() { return CODES.keySet(); }
}
