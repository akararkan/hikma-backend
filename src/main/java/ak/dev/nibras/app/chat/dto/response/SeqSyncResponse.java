package ak.dev.nibras.app.chat.dto.response;

import java.util.List;

/**
 * Catch-up by number (nibras-mobile docs/chat/BRIEF.md §15): the messages numbered after the client's cursor, oldest
 * first, including tombstones and system notes. {@code upToSeq} is the last number this page covered, counting the
 * numbers withheld from this reader (deleted for them, before their history floor), so the app can move its cursor
 * there and never mistake a withheld number for a gap. Repeat while {@code hasMore}.
 */
public record SeqSyncResponse(List<MessageResponse> items, long upToSeq, long lastSeq, boolean hasMore) {}
