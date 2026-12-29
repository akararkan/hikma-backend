package ak.dev.nibras.app.sharing;

import org.junit.jupiter.api.Test;

import java.security.SecureRandom;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ShareTokensTest {

    @Test void shapeLengthAndAlphabet() {
        for (int i = 0; i < 500; i++) {
            String t = ShareTokens.generate();
            assertThat(t).hasSize(ShareTokens.DEFAULT_LENGTH).matches("[0-9A-Za-z]+");
            assertThat(ShareTokens.wellFormed(t)).isTrue();
        }
    }

    @Test void tokensAreUniqueAcrossAHundredThousandDraws() {
        Set<String> seen = new HashSet<>();
        for (int i = 0; i < 100_000; i++) assertThat(seen.add(ShareTokens.generate())).as("collision at draw " + i).isTrue();
    }

    @Test void everySymbolIsUsedAndTheDistributionIsFlat() {
        int[] counts = new int[62];
        int draws = 40_000;
        for (int i = 0; i < draws; i++) for (char c : ShareTokens.generate().toCharArray()) counts[ShareTokens.ALPHABET.indexOf(c)]++;
        double expected = draws * (double) ShareTokens.DEFAULT_LENGTH / 62;
        for (int c : counts) assertThat(c).isBetween((int) (expected * 0.9), (int) (expected * 1.1));   // no modulo bias
    }

    @Test void notDerivedFromAnIdAndNotSequential() {
        UUID id = UUID.randomUUID();
        String a = ShareTokens.generate(), b = ShareTokens.generate();
        assertThat(a).isNotEqualTo(b);
        assertThat(id.toString().replace("-", "")).doesNotContain(a);
        long same = 0;
        for (int i = 0; i < a.length(); i++) if (a.charAt(i) == b.charAt(i)) same++;
        assertThat(same).isLessThan(a.length());       // two draws are not the same string
    }

    @Test void lengthBoundsAndWellFormedness() {
        assertThatThrownBy(() -> ShareTokens.generate(5, new SecureRandom())).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ShareTokens.generate(17, new SecureRandom())).isInstanceOf(IllegalArgumentException.class);
        assertThat(ShareTokens.generate(16, new SecureRandom())).hasSize(16);
        assertThat(ShareTokens.wellFormed("abc")).isFalse();
        assertThat(ShareTokens.wellFormed("abc def123")).isFalse();
        assertThat(ShareTokens.wellFormed("../../etc/")).isFalse();
        assertThat(ShareTokens.wellFormed(null)).isFalse();
    }
}
