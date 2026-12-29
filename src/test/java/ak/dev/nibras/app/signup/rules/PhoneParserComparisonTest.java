package ak.dev.nibras.app.signup.rules;

import ak.dev.nibras.app.signup.rules.ContactRules.ParsedNumber;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * libphonenumber against the shared golden vectors and against the built-in parser. Both must agree on every golden vector;
 * the documented, intentional differences are pinned below so a library upgrade that changes them is noticed.
 */
class PhoneParserComparisonTest {

    static final LibPhoneNumberParser LIB = new LibPhoneNumberParser();
    static final PhoneParser BUILT_IN = PhoneParser.INSTANCE;

    static final ContactRules.NumberParser DEFAULT = new FallbackNumberParser(LIB, BUILT_IN);

    @Test
    void theDefaultParserKeepsEveryGoldenVector() throws Exception {
        JsonNode cases = GoldenSupport.load("/signup/phone-vectors.json").get("cases");
        for (JsonNode c : cases) {
            String raw = c.get("raw").asText();
            ParsedNumber p = DEFAULT.parse(raw, c.get("region").asText());
            String label = "'" + raw + "' in " + c.get("region").asText();
            if (c.get("e164").isNull()) {
                assertThat(p).as(label).isNull();
            } else {
                assertThat(p).as(label).isNotNull();
                assertThat(p.e164()).as(label).isEqualTo(c.get("e164").asText());
                assertThat(p.mobile()).as(label + " mobile").isEqualTo(c.get("mobile").asBoolean());
            }
        }
    }

    @Test
    void libraryAloneAgreesWithTheVectorsExceptWhereItCallsAShapeInvalid() throws Exception {
        JsonNode cases = GoldenSupport.load("/signup/phone-vectors.json").get("cases");
        java.util.List<String> differences = new java.util.ArrayList<>();
        for (JsonNode c : cases) {
            String raw = c.get("raw").asText();
            ParsedNumber lib = LIB.parse(raw, c.get("region").asText());
            ParsedNumber golden = BUILT_IN.parse(raw, c.get("region").asText());
            if (lib == null ? golden != null : !lib.equals(golden)) differences.add(raw + " [" + c.get("region").asText() + "]");
        }
        // Intentional: Iraq 072x is not an assigned mobile range, so the library calls it invalid (the default parser keeps the shape, not mobile).
        // Only landline-shaped Iraqi test numbers may differ; any other difference is a regression.
        assertThat(differences).as("differences between the library alone and the vectors").containsExactlyInAnyOrder(
                EXPECTED_DIFFERENCES.toArray(new String[0]));
    }

    static final java.util.List<String> EXPECTED_DIFFERENCES = java.util.List.of("07201234567 [IQ]");

    @Test
    void differenceOne_the_library_checks_the_real_numbering_plan() {
        // 8 to 15 digits with a known calling code passes the built-in parser as mobile, but +49 000 0000 is not a German number.
        assertThat(BUILT_IN.parse("+49 000 0000", "DE").mobile()).isTrue();
        assertThat(LIB.parse("+49 000 0000", "DE")).isNull();
        // through the default parser the shape is kept but it is never mobile: no code is sent to it
        ParsedNumber viaDefault = DEFAULT.parse("+49 000 0000", "DE");
        assertThat(viaDefault).isNotNull();
        assertThat(viaDefault.mobile()).isFalse();
        assertThat(LIB.parse("+1 555 1234", "US")).isNull();
    }

    @Test
    void differenceTwo_mobile_is_exact_for_every_country_not_only_iraq() {
        // UK 0161 is Manchester (landline); the built-in parser accepts every non-Iraqi number as mobile.
        ParsedNumber lib = LIB.parse("0161 496 0000", "GB");
        ParsedNumber builtIn = BUILT_IN.parse("0161 496 0000", "GB");
        assertThat(builtIn).isNotNull();
        assertThat(builtIn.mobile()).isTrue();
        if (lib != null) assertThat(lib.mobile()).isFalse();
        assertThat(LIB.parse("07911 123456", "GB").mobile()).isTrue();
        // the US/Canada plan cannot tell mobile from fixed line: the library says "fixed line or mobile", which counts as mobile
        assertThat(LIB.parse("+1 415 555 2671", "US")).isNotNull();
    }

    @Test
    void differenceThree_the_library_rejects_extensions_and_letters() {
        assertThat(LIB.parse("0750 123 4567 ext 1", "IQ")).isNull();
        assertThat(LIB.parse("0750 123 4567 x12", "IQ")).isNull();
        assertThat(LIB.parse("+964 750 123 4567 #", "IQ")).isNull();
    }

    @Test
    void nullAndJunkAreNeverAnError() {
        assertThat(LIB.parse(null, "IQ")).isNull();
        assertThat(LIB.parse("", "IQ")).isNull();
        assertThat(LIB.parse("0750 123 4567", null)).isNull();
        assertThat(LIB.parse("0750 123 4567", "ZZ")).isNull();
        assertThat(LIB.parse("x".repeat(500), "IQ")).isNull();
    }

    @Test
    void theFallbackParserUsesTheBuiltInOnlyWhenTheLibraryFails() {
        ContactRules.NumberParser broken = (raw, region) -> { throw new IllegalStateException("library broke"); };
        assertThat(new FallbackNumberParser(broken, BUILT_IN).parse("0750 123 4567", "IQ").e164()).isEqualTo("+9647501234567");
        assertThat(new FallbackNumberParser(broken, BUILT_IN).parse("abc", "IQ")).isNull();
        // a number the library calls invalid is never mobile, whatever the built-in says
        assertThat(new FallbackNumberParser(LIB, BUILT_IN).parse("+49 000 0000", "DE").mobile()).isFalse();
        assertThat(new FallbackNumberParser(LIB, BUILT_IN).parse("0750 123 4567", "IQ").e164()).isEqualTo("+9647501234567");
    }
}
