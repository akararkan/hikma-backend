package ak.dev.nibras.app.translation;

/**
 * A machine-translation backend (owner decision: which provider, which account, which privacy terms). Implementations
 * never log the text they translate. Language codes are Nibras's own: {@code ckb} (Sorani), {@code kmr} (Kurmanji),
 * {@code ar}, {@code en}; each provider maps them to its own codes.
 */
public interface TranslationProvider {

    /** Stable id stored with every cached translation ({@code google}, {@code libretranslate}, {@code deepl}). */
    String name();

    /** Whether this provider can translate INTO {@code target} (a Nibras code). */
    boolean supports(String target);

    /**
     * @return the translation; throws {@link TranslationException} with a stable code on failure
     *         ({@code TRANSLATION_LANGUAGE_UNSUPPORTED}, {@code TRANSLATION_FAILED}, {@code TRANSLATION_RATE_LIMITED})
     */
    Translation translate(String text, String target);

    record Translation(String text, String detectedSource) { }
}
