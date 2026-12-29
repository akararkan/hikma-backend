package ak.dev.nibras.app.translation;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * DeepL ({@code POST /v2/translate}, {@code DeepL-Auth-Key} header). DeepL has no Kurdish, so only Arabic and English
 * targets are supported; a Sorani or Kurmanji request answers {@code TRANSLATION_LANGUAGE_UNSUPPORTED}.
 */
public class DeeplTranslationProvider implements TranslationProvider {

    private static final Map<String, String> CODES = Map.of("ar", "AR", "en", "EN-US");

    private final TranslationProperties props;
    private final HttpTranslationSupport http;
    private final ObjectMapper json;

    public DeeplTranslationProvider(TranslationProperties props, ObjectMapper json) {
        this.props = props; this.json = json; this.http = new HttpTranslationSupport(props);
    }

    @Override public String name() { return "deepl"; }

    @Override public boolean supports(String target) { return target != null && CODES.containsKey(target); }

    @Override
    public Translation translate(String text, String target) {
        if (!supports(target)) throw new TranslationException("TRANSLATION_LANGUAGE_UNSUPPORTED", "DeepL has no " + target, false);
        Map<String, String> form = new LinkedHashMap<>();
        form.put("text", text);
        form.put("target_lang", CODES.get(target));
        String out = http.post(props.getDeepl().getBaseUrl(), "application/x-www-form-urlencoded",
                HttpTranslationSupport.form(form), Map.of("Authorization", "DeepL-Auth-Key " + props.getDeepl().getApiKey()));
        try {
            JsonNode t = json.readTree(out).path("translations").path(0);
            String translated = t.path("text").asText(null);
            if (translated == null) throw new TranslationException("TRANSLATION_FAILED", "empty provider answer", true);
            String src = t.path("detected_source_language").asText(null);
            return new Translation(translated, src == null ? null : src.toLowerCase(Locale.ROOT));
        } catch (TranslationException e) { throw e; }
        catch (Exception e) { throw new TranslationException("TRANSLATION_FAILED", "unreadable provider answer", true); }
    }
}
