package ak.dev.nibras.app.translation;

import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.Optional;

/**
 * Picks the configured provider. Nothing is active until both the provider and its key/URL are set: the default
 * ({@code NONE}) keeps caption translation answering 501, which is the owner-decision state.
 */
@Slf4j
@Component
public class TranslationProviders {

    private final TranslationProperties props;
    private final ObjectMapper json;
    private volatile TranslationProvider cached;
    private volatile String cachedFor;

    public TranslationProviders(TranslationProperties props, ObjectMapper json) {
        this.props = props; this.json = json;
    }

    public Optional<TranslationProvider> active() {
        String key = props.providerKey() + "|" + props.getGoogle().getApiKey().isBlank() + "|" + props.getLibre().getBaseUrl()
                + "|" + props.getDeepl().getApiKey().isBlank();
        if (key.equals(cachedFor)) return Optional.ofNullable(cached);
        TranslationProvider p = build();
        cached = p;
        cachedFor = key;
        if (p != null) log.info("[TRANSLATION] provider active: {}", p.name());
        return Optional.ofNullable(p);
    }

    private TranslationProvider build() {
        return switch (props.providerKey()) {
            case "GOOGLE" -> blank(props.getGoogle().getApiKey()) ? null : new GoogleTranslationProvider(props, json);
            case "LIBRETRANSLATE", "LIBRE" -> blank(props.getLibre().getBaseUrl()) ? null : new LibreTranslateProvider(props, json);
            case "DEEPL" -> blank(props.getDeepl().getApiKey()) ? null : new DeeplTranslationProvider(props, json);
            default -> null;
        };
    }

    private static boolean blank(String s) { return s == null || s.isBlank(); }
}
