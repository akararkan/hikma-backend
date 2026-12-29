package ak.dev.nibras.app.chat.settings;

import java.util.Collection;

/**
 * Read / delivered CURSOR math (spec §2.6). One cursor per member per chat — the id of the last message the member
 * has seen — so "seen by 12" and "delivered to all" are computed from a handful of numbers, never from one row
 * per message per member. Message ids are snowflakes: monotonic per node, so id order is the conversation order
 * (this is the repo's equivalent of the spec's per-conversation {@code seq}).
 */
public final class ReceiptCursors {

    private ReceiptCursors() {}

    /** How many members have seen {@code messageId}: those whose read cursor has reached it. */
    public static int seenBy(long messageId, Collection<Long> readCursors) {
        int n = 0;
        for (Long c : readCursors) if (c != null && c >= messageId) n++;
        return n;
    }

    /** Delivered to ALL other members: every cursor has reached the message. An empty audience is vacuously true. */
    public static boolean deliveredToAll(long messageId, Collection<Long> deliveredCursors) {
        for (Long c : deliveredCursors) if (c == null || c < messageId) return false;
        return true;
    }

    /** Cursors only ever move forward, and never past the newest message that exists. */
    public static long advance(long current, long proposed, long newestMessageId) {
        long bounded = Math.min(proposed, newestMessageId);
        return Math.max(current, bounded);
    }
}
