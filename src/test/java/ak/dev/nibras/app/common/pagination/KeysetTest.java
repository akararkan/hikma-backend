package ak.dev.nibras.app.common.pagination;

import ak.dev.nibras.app.common.exception.BadRequestException;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class KeysetTest {

    @Test
    void roundTripsTimeWithMicrosecondsAndId() {
        Keyset k = new Keyset(LocalDateTime.of(2026, 12, 19, 10, 15, 30, 123_456_000), UUID.randomUUID());
        assertThat(Keyset.decode(k.encode())).isEqualTo(k);
        assertThat(k.encode()).doesNotContain("=", "+", "/");
    }

    @Test
    void blankMeansFirstPageAndGarbageIsA400() {
        assertThat(Keyset.decode(null)).isNull();
        assertThat(Keyset.decode("  ")).isNull();
        assertThatThrownBy(() -> Keyset.decode("not-a-cursor")).isInstanceOf(BadRequestException.class);
        assertThatThrownBy(() -> Keyset.decode("bm8tc2VwYXJhdG9y")).isInstanceOf(BadRequestException.class);
    }

    @Test
    void clampKeepsLimitsSane() {
        assertThat(Keyset.clamp(null)).isEqualTo(Keyset.DEFAULT_LIMIT);
        assertThat(Keyset.clamp(0)).isEqualTo(Keyset.DEFAULT_LIMIT);
        assertThat(Keyset.clamp(7)).isEqualTo(7);
        assertThat(Keyset.clamp(10_000)).isEqualTo(Keyset.MAX_LIMIT);
    }

    @Test
    void sliceUsesTheExtraRowOnlyToKnowThereIsMore() {
        LocalDateTime t = LocalDateTime.of(2026, 1, 1, 0, 0);
        List<Integer> rows = List.of(1, 2, 3);
        Function<Integer, Keyset> pos = i -> new Keyset(t.minusMinutes(i), new UUID(0, i));

        CursorSlice<String> more = CursorSlice.of(rows, 2, pos, page -> page.stream().map(String::valueOf).toList());
        assertThat(more.items()).containsExactly("1", "2");
        assertThat(more.hasMore()).isTrue();
        assertThat(Keyset.decode(more.nextCursor())).isEqualTo(pos.apply(2));

        CursorSlice<String> last = CursorSlice.of(rows, 3, pos, page -> page.stream().map(String::valueOf).toList());
        assertThat(last.hasMore()).isFalse();
        assertThat(last.nextCursor()).isNull();
    }
}
