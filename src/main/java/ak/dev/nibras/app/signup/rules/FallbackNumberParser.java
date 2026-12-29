package ak.dev.nibras.app.signup.rules;

import ak.dev.nibras.app.signup.rules.ContactRules.NumberParser;
import ak.dev.nibras.app.signup.rules.ContactRules.ParsedNumber;

/**
 * The parser the services use: libphonenumber first, with the built-in {@link PhoneParser} behind it.
 * <ul>
 *   <li>The library says the number is valid: its answer is used (exact "mobile" for every country).</li>
 *   <li>The library says it is not a valid number but the built-in parser finds a plausible E.164 shape: the E.164 is kept
 *       (the golden vectors expect it, e.g. Iraq 072x) but the number is never "mobile", so no code is ever sent to it and it is
 *       never uploaded as a contact.</li>
 *   <li>The library itself fails (unexpected runtime error, missing class): the built-in answer is used unchanged.</li>
 * </ul>
 * Nothing here logs.
 */
public final class FallbackNumberParser implements NumberParser {

    private final NumberParser primary;
    private final NumberParser fallback;

    public FallbackNumberParser(NumberParser primary, NumberParser fallback) {
        this.primary = primary;
        this.fallback = fallback;
    }

    @Override
    public ParsedNumber parse(String raw, String region) {
        ParsedNumber p;
        try {
            p = primary.parse(raw, region);
        } catch (RuntimeException | LinkageError e) {
            return fallback.parse(raw, region);
        }
        if (p != null) return p;
        ParsedNumber b = fallback.parse(raw, region);
        return b == null ? null : new ParsedNumber(b.e164(), false);
    }
}
