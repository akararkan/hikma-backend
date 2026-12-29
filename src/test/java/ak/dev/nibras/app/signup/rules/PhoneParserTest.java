package ak.dev.nibras.app.signup.rules;

import ak.dev.nibras.app.signup.rules.ContactRules.ParsedNumber;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** The built-in parser against docs/signup/code/phone-vectors.json (shared with the TypeScript and web ports), plus extra cases. */
class PhoneParserTest {

    private static ParsedNumber parse(String raw, String region) {
        return PhoneParser.INSTANCE.parse(raw, region);
    }

    @Test
    void sharedVectors() throws Exception {
        JsonNode cases = GoldenSupport.load("/signup/phone-vectors.json").get("cases");
        assertThat(cases.size()).isGreaterThanOrEqualTo(30);
        for (JsonNode c : cases) {
            String raw = c.get("raw").asText();
            ParsedNumber p = parse(raw, c.get("region").asText());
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
    void onlySpaceTabNbspDotDashAndParenthesesAreIgnored() {
        assertThat(parse("0750\t123\u00A04567", "IQ").e164()).isEqualTo("+9647501234567");
        assertThat(parse("0750\u2009123 4567", "IQ")).isNull();          // thin space is not ignored
        assertThat(parse("0750 123 4567 ext 1", "IQ")).isNull();
        assertThat(parse(null, "IQ")).isNull();
    }

    @Test
    void innerZeroOnlyDirectlyAfterCountryCode() {
        assertThat(parse("+964(0)7501234567", "TR").e164()).isEqualTo("+9647501234567");
        assertThat(parse("+964 750 (0) 1234567", "IQ")).isNull();
        assertThat(parse("+964 07501234567", "IQ")).isNull();
    }

    @Test
    void regionIsCaseInsensitive() {
        assertThat(parse("0532 123 45 67", "tr").e164()).isEqualTo("+905321234567");
        assertThat(parse("0532 123 45 67", "Tr").e164()).isEqualTo("+905321234567");
        assertThat(parse("0532 123 45 67", "ZZ")).isNull();
        assertThat(parse("0532 123 45 67", null)).isNull();
    }

    @Test
    void nanpTerritoriesUseCallingCodeOne() {
        assertThat(PhoneParser.callingCodeOf("AS")).isEqualTo("1");          // 1684 in the picker list
        assertThat(PhoneParser.callingCodeOf("jm")).isEqualTo("1");
        assertThat(parse("876 555 1234", "JM").e164()).isEqualTo("+18765551234");
        assertThat(PhoneParser.regionOf("+16845551234")).isEqualTo("US");
    }

    @Test
    void regionOfUsesLongestCallingCodePrefix() {
        assertThat(PhoneParser.regionOf("+9647501234567")).isEqualTo("IQ");
        assertThat(PhoneParser.regionOf("+447911123456")).isEqualTo("GB");
        assertThat(PhoneParser.regionOf("+14155552671")).isEqualTo("US");
        assertThat(PhoneParser.regionOf("+79161234567")).isEqualTo("RU");
        assertThat(PhoneParser.regionOf("+905321234567")).isEqualTo("TR");
        assertThat(PhoneParser.regionOf("+999991234567")).isNull();
        assertThat(PhoneParser.regionOf("not a number")).isNull();
        assertThat(PhoneParser.regionOf(null)).isNull();
    }

    @Test
    void splitCountry() {
        assertThat(PhoneParser.splitCountry("+9647501234567")).containsExactly("964", "7501234567");
        assertThat(PhoneParser.splitCountry("+14155552671")).containsExactly("1", "4155552671");
        assertThat(PhoneParser.splitCountry("+999991234567")).isNull();
    }

    @Test
    void zeroZeroAlwaysMeansInternational() {
        ParsedNumber p = parse("005321234567", "TR");              // 00 + 53 (Cuba), not a Turkish number
        assertThat(p).isNotNull();
        assertThat(p.e164()).isEqualTo("+5321234567");
    }

    @Test
    void lengthBounds() {
        assertThat(parse("+1234567", "IQ")).isNull();               // 7 digits
        assertThat(parse("+9715012345", "IQ").e164()).isEqualTo("+9715012345");   // 10 digits, accepted
        assertThat(parse("+971501234567890", "IQ")).isNotNull();    // exactly 15 digits
        assertThat(parse("+9715012345678901", "IQ")).isNull();      // 16 digits
    }

    @Test
    void everyDialCodeRegionResolvesBack() {
        // not every ISO2 maps back (shared codes), but every calling code of a region is a known one
        for (String iso : new String[]{"IQ", "TR", "IR", "GB", "DE", "SA", "AE", "US", "CA", "RU", "KZ"}) {
            String code = PhoneParser.callingCodeOf(iso);
            assertThat(code).as(iso).isNotNull();
            assertThat(PhoneParser.regionOf("+" + code + "123456789")).as(iso).isNotNull();
        }
        assertThat(PhoneParser.callingCodeOf("ZZ")).isNull();
    }
}
