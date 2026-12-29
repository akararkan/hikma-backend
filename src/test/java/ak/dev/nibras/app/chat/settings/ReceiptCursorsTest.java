package ak.dev.nibras.app.chat.settings;

import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class ReceiptCursorsTest {

    @Test void seenByCountsCursorsThatReachedTheMessage() {
        assertThat(ReceiptCursors.seenBy(100, List.of(50L, 100L, 150L, 99L))).isEqualTo(2);
        assertThat(ReceiptCursors.seenBy(100, List.of())).isZero();
        assertThat(ReceiptCursors.seenBy(100, Arrays.asList(null, 100L))).isEqualTo(1);
    }

    @Test void deliveredToAllNeedsEveryCursor() {
        assertThat(ReceiptCursors.deliveredToAll(100, List.of(100L, 200L))).isTrue();
        assertThat(ReceiptCursors.deliveredToAll(100, List.of(100L, 99L))).isFalse();
        assertThat(ReceiptCursors.deliveredToAll(100, List.of())).isTrue();
        assertThat(ReceiptCursors.deliveredToAll(100, Arrays.asList(100L, null))).isFalse();
    }

    @Test void cursorsOnlyMoveForwardAndNeverPastTheNewestMessage() {
        assertThat(ReceiptCursors.advance(10, 20, 100)).isEqualTo(20);
        assertThat(ReceiptCursors.advance(30, 20, 100)).isEqualTo(30);     // never backwards
        assertThat(ReceiptCursors.advance(10, 500, 100)).isEqualTo(100);   // never past what exists
    }

    @Test void aThousandMemberGroupIsAThousandNumbersNotAMillionRows() {
        List<Long> cursors = new java.util.ArrayList<>();
        for (int i = 0; i < 1000; i++) cursors.add((long) i * 10);
        assertThat(ReceiptCursors.seenBy(5_000, cursors)).isEqualTo(500);
    }
}
