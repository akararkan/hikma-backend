package ak.dev.nibras.app.translation;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * Caption translation ({@code nibras.translation.*}). OFF until the owner picks a provider and supplies its key
 * (spec §13.9): {@code provider: NONE | GOOGLE | LIBRETRANSLATE | DEEPL}. Keys come from the environment only.
 */
@Component
@Getter
@Setter
@ConfigurationProperties(prefix = "nibras.translation")
public class TranslationProperties {

    private String provider = "NONE";
    private int connectTimeoutMs = 3000;
    private int timeoutMs = 8000;
    /** Longest caption sent to a provider (characters); longer captions are cut at this length. */
    private int maxChars = 2200;
    /** Per-user translations per minute (a provider bill and an abuse surface). */
    private int perUserPerMinute = 20;

    private Google google = new Google();
    private Libre libre = new Libre();
    private Deepl deepl = new Deepl();

    @Getter @Setter
    public static class Google {
        /** Cloud Translation v2 (Basic) REST endpoint. */
        private String baseUrl = "https://translation.googleapis.com/language/translate/v2";
        private String apiKey = "";
    }

    @Getter @Setter
    public static class Libre {
        /** A self-hosted LibreTranslate instance, e.g. http://libretranslate:5000. */
        private String baseUrl = "";
        private String apiKey = "";
        /** Target languages this instance's models cover (Nibras codes). Kurdish availability depends on the models installed. */
        private List<String> languages = new ArrayList<>(List.of("ar", "en"));
    }

    @Getter @Setter
    public static class Deepl {
        /** api-free.deepl.com for free keys, api.deepl.com for paid keys. */
        private String baseUrl = "https://api-free.deepl.com/v2/translate";
        private String apiKey = "";
    }

    public String providerKey() { return provider == null ? "NONE" : provider.trim().toUpperCase(java.util.Locale.ROOT); }
}
