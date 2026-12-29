package ak.dev.nibras.app.activity.v2;

import ak.dev.nibras.app.common.exception.AppException;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.Base64;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/** The opaque cursor: round trip, and every way a cursor can be wrong answers 400 INVALID_CURSOR. */
class ActivityCursorTest {

    final ActivityCursor codec = new ActivityCursor("test-secret");
    final UUID me = UUID.randomUUID();
    final Instant from = Instant.parse("2026-12-01T00:00:00Z"), to = Instant.parse("2026-12-31T00:00:00Z");
    final ActivityCursor.Filters likes = new ActivityCursor.Filters(ActivityCategory.LIKES, "reel", from, to, false);
    final ActivityCursor.Position pos = new ActivityCursor.Position(Instant.parse("2026-12-24T07:12:09.123Z"), UUID.randomUUID());

    @Test void roundTripKeepsTimeToTheMillisecondAndTheTieId() {
        String c = codec.encode(me, likes, pos);
        assertTrue(c.matches("[A-Za-z0-9_-]+"), "url-safe, unpadded");
        assertEquals(pos, codec.decode(me, likes, c));
    }

    @Test void blankCursorIsTheFirstPage() {
        assertNull(codec.decode(me, likes, null));
        assertNull(codec.decode(me, likes, " "));
    }

    @Test void tamperedCursorIsRejected() {
        String c = codec.encode(me, likes, pos);
        byte[] raw = Base64.getUrlDecoder().decode(c);
        raw[5] ^= 0x01;                                                  // move the time by a bit
        String tampered = Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
        assertInvalid(() -> codec.decode(me, likes, tampered));
        assertInvalid(() -> codec.decode(me, likes, c.substring(0, c.length() - 2)));
        assertInvalid(() -> codec.decode(me, likes, "not*base64!"));
        assertInvalid(() -> codec.decode(me, likes, "AAAA"));
    }

    @Test void cursorOfOtherFiltersSortCategoryOrUserIsRejected() {
        String c = codec.encode(me, likes, pos);
        assertInvalid(() -> codec.decode(me, new ActivityCursor.Filters(ActivityCategory.LIKES, "post", from, to, false), c));
        assertInvalid(() -> codec.decode(me, new ActivityCursor.Filters(ActivityCategory.LIKES, null, from, to, false), c));
        assertInvalid(() -> codec.decode(me, new ActivityCursor.Filters(ActivityCategory.LIKES, "reel", from, null, false), c));
        assertInvalid(() -> codec.decode(me, new ActivityCursor.Filters(ActivityCategory.LIKES, "reel", from, to, true), c));
        assertInvalid(() -> codec.decode(me, new ActivityCursor.Filters(ActivityCategory.REELS, "reel", from, to, false), c));
        assertInvalid(() -> codec.decode(UUID.randomUUID(), likes, c));
        assertInvalid(() -> new ActivityCursor("other-secret").decode(me, likes, c));
    }

    private static void assertInvalid(org.junit.jupiter.api.function.Executable e) {
        AppException ex = assertThrows(AppException.class, e);
        assertEquals(400, ex.getStatus().value());
        assertEquals("INVALID_CURSOR", ex.getErrorCode());
    }
}
