package ak.dev.nibras.app.guest.api;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class GuestCursorTest {

    private static String raw(String s) { return Base64.getUrlEncoder().withoutPadding().encodeToString(s.getBytes(StandardCharsets.UTF_8)); }

    @Test
    void roundTripKeepsTypedParts() {
        UUID id = UUID.randomUUID();
        Instant t = Instant.parse("2026-12-01T10:00:00Z");
        String c = GuestCursor.encode("r", "ckb", 12L, t, id);
        assertThat(GuestCursor.decode(c, "r", "wltu")).containsExactly("ckb", "12", t.toString(), id.toString());
        assertThat(c).matches("^[A-Za-z0-9_-]+$");
    }

    @Test
    void wrongTagLengthOrTypeIsBad() {
        UUID id = UUID.randomUUID();
        String c = GuestCursor.encode("p", 5L, id);
        assertThatThrownBy(() -> GuestCursor.decode(c, "r", "lu")).isInstanceOf(GuestCursor.BadCursor.class);   // tag
        assertThatThrownBy(() -> GuestCursor.decode(c, "p", "l")).isInstanceOf(GuestCursor.BadCursor.class);    // count
        assertThatThrownBy(() -> GuestCursor.decode(c, "p", "ul")).isInstanceOf(GuestCursor.BadCursor.class);   // order of types
    }

    @Test
    void injectionAndGarbageAreRejectedNotPassedOn() {
        for (String bad : new String[]{null, "", "!!!", "a b", "../../x", "x".repeat(400),
                raw("p|1'; drop table guest_posts;--|" + UUID.randomUUID()),
                raw("p|1 or 1=1|" + UUID.randomUUID()),
                raw("p|99999999999999999999|" + UUID.randomUUID()),
                raw("p|1|not-a-uuid"),
                raw("p|1|" + UUID.randomUUID() + "|extra")}) {
            assertThatThrownBy(() -> GuestCursor.decode(bad, "p", "lu")).isInstanceOf(GuestCursor.BadCursor.class);
        }
    }

    @Test
    void badInstantAndWordAreRejected() {
        assertThatThrownBy(() -> GuestCursor.decode(raw("t|yesterday"), "t", "t")).isInstanceOf(GuestCursor.BadCursor.class);
        assertThatThrownBy(() -> GuestCursor.decode(raw("w|CKB"), "w", "w")).isInstanceOf(GuestCursor.BadCursor.class);
        assertThat(GuestCursor.decode(raw("w|ckb"), "w", "w")).isEqualTo(List.of("ckb"));
    }
}
