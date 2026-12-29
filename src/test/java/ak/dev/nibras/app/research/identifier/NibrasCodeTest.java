package ak.dev.nibras.app.research.identifier;

import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.Set;
import java.util.SplittableRandom;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class NibrasCodeTest {

    private static final Pattern SHAPE = Pattern.compile("^NIBRAS-[0-9A-HJKMNP-TV-Z]{4}-[0-9A-HJKMNP-TV-Z]{4}-[0-9A-HJKMNP-TV-Z]{4}$");
    private static final String ALPHABET = "0123456789ABCDEFGHJKMNPQRSTVWXYZ";

    @Test
    void pinned_codes_never_change() {
        // Printed codes are permanent: if one of these moves, every future paper's code would follow different rules.
        assertThat(NibrasCode.of(1)).isEqualTo("NIBRAS-BHAA-YWWG-DM51");
        assertThat(NibrasCode.of(2)).isEqualTo("NIBRAS-41F3-HDNM-BC5V");
        assertThat(NibrasCode.of(42)).isEqualTo("NIBRAS-APJH-DHCM-2N1E");
        assertThat(NibrasCode.of(1_000_000_000_000L)).isEqualTo("NIBRAS-38G3-ZGN0-QY8Q");
        assertThat(NibrasCode.of(NibrasCode.CAPACITY - 1)).isEqualTo("NIBRAS-9XP0-WKHW-V7X0");
    }

    @Test
    void every_code_has_the_nibras_shape() {
        SplittableRandom rnd = new SplittableRandom(7);
        for (int i = 0; i < 20_000; i++) {
            long n = 1 + rnd.nextLong(NibrasCode.CAPACITY - 1);
            assertThat(NibrasCode.of(n)).matches(SHAPE);
        }
    }

    @Test
    void the_first_half_million_papers_all_get_different_codes() {
        Set<String> seen = new HashSet<>();
        for (long n = 1; n <= 500_000; n++) assertThat(seen.add(NibrasCode.of(n))).as("paper %d", n).isTrue();
    }

    @Test
    void the_scramble_is_one_to_one_so_codes_never_repeat() {
        SplittableRandom rnd = new SplittableRandom(11);
        for (int i = 0; i < 200_000; i++) {
            long n = rnd.nextLong(NibrasCode.CAPACITY);
            long p = NibrasCode.permute(n);
            assertThat(p).isBetween(0L, NibrasCode.CAPACITY - 1);
            assertThat(NibrasCode.unpermute(p)).isEqualTo(n);
        }
    }

    @Test
    void room_for_eighteen_thousand_trillion_papers() {
        assertThat(NibrasCode.CAPACITY).isEqualTo(18_014_398_509_481_984L);
        assertThat(NibrasCode.CAPACITY).isGreaterThan(1_000_000_000_000_000L);
        assertThatThrownBy(() -> NibrasCode.of(0)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> NibrasCode.of(NibrasCode.CAPACITY)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void consecutive_papers_do_not_get_look_alike_codes() {
        String a = NibrasCode.of(1000).substring(7);
        String b = NibrasCode.of(1001).substring(7);
        int same = 0;
        for (int i = 0; i < a.length(); i++) if (a.charAt(i) == b.charAt(i)) same++;
        assertThat(same).isLessThan(5);
    }

    @Test
    void a_code_reads_back_to_its_paper_however_it_is_typed() {
        String code = NibrasCode.of(777);
        assertThat(NibrasCode.decode(code)).hasValue(777);
        assertThat(NibrasCode.decode(code.toLowerCase())).hasValue(777);
        assertThat(NibrasCode.decode(code.substring(7).replace("-", ""))).hasValue(777);
        assertThat(NibrasCode.decode(" " + code.replace("-", " ") + " ")).hasValue(777);
        String withO = code.replace('0', 'O');
        assertThat(NibrasCode.decode(withO)).hasValue(777);
    }

    @Test
    void one_mistyped_character_is_always_caught() {
        SplittableRandom rnd = new SplittableRandom(3);
        for (int k = 0; k < 300; k++) {
            String code = NibrasCode.of(1 + rnd.nextLong(NibrasCode.CAPACITY - 1));
            char[] body = code.substring(7).replace("-", "").toCharArray();
            for (int pos = 0; pos < body.length; pos++) {
                for (char c : ALPHABET.toCharArray()) {
                    if (c == body[pos]) continue;
                    char[] typo = body.clone();
                    typo[pos] = c;
                    assertThat(NibrasCode.isValid(new String(typo))).as("%s with %s at %d", code, c, pos).isFalse();
                }
            }
        }
    }

    @Test
    void anything_else_is_not_a_code() {
        for (String s : new String[] { null, "", "IRC-2026-000042", "NIBRAS-", "NIBRAS-BHAA-YWWG-DM5", "NIBRAS-BHAA-YWWG-DM5U",
                "NIBRAS-BHAA-YWWG-DM51-0", "'; DROP TABLE researches; --" }) {
            assertThat(NibrasCode.isValid(s)).as(String.valueOf(s)).isFalse();
        }
    }
}
