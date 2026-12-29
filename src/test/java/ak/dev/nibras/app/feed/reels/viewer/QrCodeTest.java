package ak.dev.nibras.app.feed.reels.viewer;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.util.HexFormat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The QR encoder against an independent implementation: {@code reference-matrices.json} holds module matrices made by
 * the `qrcode` npm package (byte mode, level M, each of the 8 masks) for links across versions 1, 4, 5, 8 and 10
 * (single and multi-block, with and without version information). Every module must match.
 */
class QrCodeTest {

    @Test
    void matchesAnIndependentEncoderModuleForModuleForEveryMask() throws Exception {
        JsonNode cases;
        try (InputStream in = getClass().getResourceAsStream("/qr/reference-matrices.json")) {
            cases = new ObjectMapper().readTree(in);
        }
        assertThat(cases.size()).isEqualTo(40);
        for (JsonNode c : cases) {
            QrCode q = QrCode.encode(c.path("text").asText(), c.path("mask").asInt());
            assertThat(q.version()).as("version for %s", c.path("text").asText()).isEqualTo(c.path("version").asInt());
            JsonNode rows = c.path("rows");
            assertThat(q.size()).isEqualTo(rows.size());
            for (int y = 0; y < q.size(); y++) {
                StringBuilder mine = new StringBuilder();
                for (int x = 0; x < q.size(); x++) mine.append(q.module(x, y) ? '1' : '0');
                assertThat(mine.toString()).as("row %d, mask %d, v%d", y, c.path("mask").asInt(), q.version()).isEqualTo(rows.get(y).asText());
            }
        }
    }

    @Test
    void reedSolomonMatchesTheWorkedExampleFromTheStandard() {
        // "HELLO WORLD" 1-M data codewords and their 10 EC codewords (the widely used worked example)
        byte[] data = HexFormat.of().parseHex("205b0b78d172dc4d4340ec11ec11ec11");
        byte[] ec = QrCode.ReedSolomon.remainder(data, QrCode.ReedSolomon.generator(10));
        assertThat(HexFormat.of().formatHex(ec)).isEqualTo("c4232777ebd7e7e25d17");
    }

    @Test
    void formatAndVersionInformationAreTheBchCodesOfTheStandard() {
        assertThat(Integer.toBinaryString(QrCode.formatBits(0))).isEqualTo("101010000010010");   // M, mask 0
        assertThat(QrCode.versionBits(7)).isEqualTo(0x07C94);
        assertThat(QrCode.versionBits(10)).isEqualTo(0x0A4D3);
    }

    @Test
    void picksAMaskByPenaltyAndRendersOxfordBlueOnWhite() {
        QrCode q = QrCode.encode("https://nibras.app/reels/6f1c2b1e-0d4e-4f5a-9b7c-1a2b3c4d5e6f");
        assertThat(q.mask()).isBetween(0, 7);
        String svg = q.toSvg(4);
        assertThat(svg).startsWith("<svg").contains("#002147").contains("#FFFFFF");
        assertThat(svg.toLowerCase()).doesNotContain("yellow").doesNotContain("#ff0").doesNotContain("#fc0");
        assertThat(q.toImage(2).getWidth()).isEqualTo((q.size() + 8) * 2);
        assertThatThrownBy(() -> QrCode.encode("x".repeat(400))).isInstanceOf(IllegalArgumentException.class);
    }
}
