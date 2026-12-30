package ak.dev.nibras.app.activity.v2;

import ak.dev.nibras.app.common.exception.AppException;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.Base64;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/** The cursor of the manage tabs: the source byte of a merged list, signature, user, filters. Old cursors stay byte for byte the same. */
class ManageCursorTest {

    final ActivityCursor codec = new ActivityCursor("test-secret");
    final UUID me = UUID.randomUUID();
    final Instant from = Instant.parse("2026-12-01T00:00:00Z"), to = Instant.parse("2026-12-31T00:00:00Z");
    final ActivityCursor.Filters likes = new ActivityCursor.Filters(ActivityCategory.MY_LIKES, null, from, to, false);
    final Instant at = Instant.parse("2026-12-24T07:12:09.123Z");
    final UUID tie = UUID.randomUUID();

    @Test void sourceZeroIsTheOldFiftyOneByteCursor() {
        String c = codec.encode(me, likes, new ActivityCursor.Position(at, tie, 0));
        assertEquals(51, Base64.getUrlDecoder().decode(c).length);
        assertEquals(new ActivityCursor.Position(at, tie, 0), codec.decode(me, likes, c));
        assertEquals(new ActivityCursor.Position(at, tie, 0), codec.decode(me, likes, codec.encode(me, likes, new ActivityCursor.Position(at, tie))));
    }

    @Test void aNonZeroSourceRoundTripsInAFiftyTwoByteCursor() {
        String c = codec.encode(me, likes, new ActivityCursor.Position(at, tie, 1));
        assertEquals(52, Base64.getUrlDecoder().decode(c).length);
        assertEquals(new ActivityCursor.Position(at, tie, 1), codec.decode(me, likes, c));
    }

    @Test void theSourceByteCannotBeChangedOrAddedOrRemoved() {
        String c = codec.encode(me, likes, new ActivityCursor.Position(at, tie, 1));
        byte[] raw = Base64.getUrlDecoder().decode(c);
        byte[] flipped = raw.clone();
        flipped[1 + 1 + 1 + 8 + 16 + 8] = 0;                                  // src 1 -> 0 (the signature no longer fits)
        assertInvalid(() -> codec.decode(me, likes, enc(flipped)));
        byte[] other = raw.clone();
        other[1 + 1 + 1 + 8 + 16 + 8] = 2;
        assertInvalid(() -> codec.decode(me, likes, enc(other)));
        byte[] v1Header = raw.clone();
        v1Header[0] = 1;                                                      // a version-1 header on a 52 byte body
        assertInvalid(() -> codec.decode(me, likes, enc(v1Header)));
        byte[] shorter = java.util.Arrays.copyOf(raw, raw.length - 1);
        assertInvalid(() -> codec.decode(me, likes, enc(shorter)));
    }

    @Test void foreignUserFiltersSortTabAndSecretAreRejected() {
        String c = codec.encode(me, likes, new ActivityCursor.Position(at, tie, 1));
        assertInvalid(() -> codec.decode(UUID.randomUUID(), likes, c));
        assertInvalid(() -> codec.decode(me, new ActivityCursor.Filters(ActivityCategory.MY_LIKES, "comment", from, to, false), c));
        assertInvalid(() -> codec.decode(me, new ActivityCursor.Filters(ActivityCategory.MY_LIKES, null, from, to, true), c));
        assertInvalid(() -> codec.decode(me, new ActivityCursor.Filters(ActivityCategory.MY_POSTS, null, from, to, false), c));
        assertInvalid(() -> codec.decode(me, new ActivityCursor.Filters(ActivityCategory.LIKES, null, from, to, false), c));
        assertInvalid(() -> new ActivityCursor("other-secret").decode(me, likes, c));
        // a position outside the requested window cannot belong to this list
        assertInvalid(() -> codec.decode(me, new ActivityCursor.Filters(ActivityCategory.MY_LIKES, null, from, at, false),
                codec.encode(me, new ActivityCursor.Filters(ActivityCategory.MY_LIKES, null, from, at, false), new ActivityCursor.Position(at, tie, 1))));
    }

    @Test void theManageTabsAreNotServedByTheOldCategoryRoute() {
        assertTrue(ActivityCategory.of("manage.posts").isEmpty());
        assertTrue(ActivityCategory.of("manage.comments").isEmpty());
        assertTrue(ActivityCategory.of("manage.likes").isEmpty());
        assertEquals(ActivityCategory.LIKES, ActivityCategory.of("likes").orElseThrow());
        assertEquals(5, java.util.Arrays.stream(ActivityCategory.values()).filter(c -> !c.isManage()).count());
        // new values sit at the end: the ordinals already written into cursors do not move
        assertEquals(0, ActivityCategory.REELS.ordinal());
        assertEquals(4, ActivityCategory.SEARCHES.ordinal());
        assertEquals(5, ActivityCategory.MY_POSTS.ordinal());
    }

    private static String enc(byte[] raw) { return Base64.getUrlEncoder().withoutPadding().encodeToString(raw); }

    private static void assertInvalid(org.junit.jupiter.api.function.Executable e) {
        AppException ex = assertThrows(AppException.class, e);
        assertEquals(400, ex.getStatus().value());
        assertEquals("INVALID_CURSOR", ex.getErrorCode());
    }
}
