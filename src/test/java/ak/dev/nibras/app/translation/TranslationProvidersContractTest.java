package ak.dev.nibras.app.translation;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The three provider adapters against a local stub server speaking each provider's documented wire format: what we
 * send (path, auth, language codes) and how answers and errors map. No real provider is contacted.
 */
class TranslationProvidersContractTest {

    HttpServer server;
    final AtomicReference<String> lastPath = new AtomicReference<>(), lastQuery = new AtomicReference<>(),
            lastBody = new AtomicReference<>(), lastAuth = new AtomicReference<>();
    volatile int status = 200;
    volatile String answer = "{}";
    final ObjectMapper json = new ObjectMapper();
    TranslationProperties props;

    @BeforeEach
    void start() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", ex -> {
            lastPath.set(ex.getRequestURI().getPath());
            lastQuery.set(ex.getRequestURI().getRawQuery());
            lastAuth.set(ex.getRequestHeaders().getFirst("Authorization"));
            lastBody.set(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] out = answer.getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(status, out.length);
            try (OutputStream os = ex.getResponseBody()) { os.write(out); }
        });
        server.start();
        props = new TranslationProperties();
        String base = "http://127.0.0.1:" + server.getAddress().getPort();
        props.getGoogle().setBaseUrl(base + "/language/translate/v2");
        props.getGoogle().setApiKey("k-123");
        props.getLibre().setBaseUrl(base + "/");
        props.getLibre().setLanguages(java.util.List.of("ar", "en", "ckb"));
        props.getDeepl().setBaseUrl(base + "/v2/translate");
        props.getDeepl().setApiKey("d-456");
    }

    @AfterEach
    void stop() { server.stop(0); }

    @Test
    void googleSendsKurmanjiAsKuAndMapsTheAnswerBack() throws Exception {
        answer = "{\"data\":{\"translations\":[{\"translatedText\":\"Silav\",\"detectedSourceLanguage\":\"ar\"}]}}";
        var t = new GoogleTranslationProvider(props, json).translate("مرحبا", "kmr");
        assertThat(t.text()).isEqualTo("Silav");
        assertThat(t.detectedSource()).isEqualTo("ar");
        assertThat(lastPath.get()).isEqualTo("/language/translate/v2");
        assertThat(lastQuery.get()).isEqualTo("key=k-123");
        var body = json.readTree(lastBody.get());
        assertThat(body.path("target").asText()).isEqualTo("ku");
        assertThat(body.path("format").asText()).isEqualTo("text");
        assertThat(new GoogleTranslationProvider(props, json).supports("ckb")).isTrue();
        assertThat(new GoogleTranslationProvider(props, json).supports("fr")).isFalse();
    }

    @Test
    void googleMapsKuDetectedSourceToKmr() {
        answer = "{\"data\":{\"translations\":[{\"translatedText\":\"Hello\",\"detectedSourceLanguage\":\"ku\"}]}}";
        assertThat(new GoogleTranslationProvider(props, json).translate("Silav", "en").detectedSource()).isEqualTo("kmr");
    }

    @Test
    void libreTranslateUsesTheConfiguredModelsAndAutoSource() throws Exception {
        props.getLibre().setApiKey("lk");
        answer = "{\"translatedText\":\"سڵاو\",\"detectedLanguage\":{\"confidence\":90,\"language\":\"en\"}}";
        var p = new LibreTranslateProvider(props, json);
        assertThat(p.supports("ckb")).isTrue();
        assertThat(p.supports("kmr")).isFalse();                       // not in this instance's models
        var t = p.translate("hello", "ckb");
        assertThat(t.text()).isEqualTo("سڵاو");
        assertThat(lastPath.get()).isEqualTo("/translate");
        var body = json.readTree(lastBody.get());
        assertThat(body.path("source").asText()).isEqualTo("auto");
        assertThat(body.path("target").asText()).isEqualTo("ckb");
        assertThat(body.path("api_key").asText()).isEqualTo("lk");
    }

    @Test
    void deeplUsesTheAuthHeaderAndRefusesKurdish() {
        answer = "{\"translations\":[{\"detected_source_language\":\"EN\",\"text\":\"مرحبا\"}]}";
        var p = new DeeplTranslationProvider(props, json);
        var t = p.translate("hello", "ar");
        assertThat(t.text()).isEqualTo("مرحبا");
        assertThat(t.detectedSource()).isEqualTo("en");
        assertThat(lastAuth.get()).isEqualTo("DeepL-Auth-Key d-456");
        assertThat(lastBody.get()).contains("target_lang=AR").contains("text=hello");
        assertThat(p.supports("ckb")).isFalse();
        assertThatThrownBy(() -> p.translate("x", "kmr")).isInstanceOf(TranslationException.class)
                .extracting(e -> ((TranslationException) e).code()).isEqualTo("TRANSLATION_LANGUAGE_UNSUPPORTED");
    }

    @Test
    void httpErrorsMapToStableCodes() {
        var p = new GoogleTranslationProvider(props, json);
        status = 429;
        assertThatThrownBy(() -> p.translate("x", "en")).extracting(e -> ((TranslationException) e).code()).isEqualTo("TRANSLATION_RATE_LIMITED");
        status = 400;
        assertThatThrownBy(() -> p.translate("x", "en")).extracting(e -> ((TranslationException) e).code()).isEqualTo("TRANSLATION_LANGUAGE_UNSUPPORTED");
        status = 503;
        assertThatThrownBy(() -> p.translate("x", "en")).extracting(e -> ((TranslationException) e).code()).isEqualTo("TRANSLATION_FAILED");
        status = 200;
        answer = "not json";
        assertThatThrownBy(() -> p.translate("x", "en")).extracting(e -> ((TranslationException) e).code()).isEqualTo("TRANSLATION_FAILED");
    }

    @Test
    void nothingIsActiveUntilAProviderAndItsKeyAreSet() {
        TranslationProperties p = new TranslationProperties();
        TranslationProviders providers = new TranslationProviders(p, json);
        assertThat(providers.active()).isEmpty();                     // NONE (the default)
        p.setProvider("google");
        assertThat(providers.active()).isEmpty();                     // no key
        p.getGoogle().setApiKey("k");
        assertThat(providers.active()).get().extracting(TranslationProvider::name).isEqualTo("google");
        p.setProvider("DEEPL");
        assertThat(providers.active()).isEmpty();                     // no DeepL key
        p.setProvider("libretranslate");
        p.getLibre().setBaseUrl("http://libre:5000");
        assertThat(providers.active()).get().extracting(TranslationProvider::name).isEqualTo("libretranslate");
    }
}
