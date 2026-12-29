package ak.dev.nibras.app.activity.v2;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.List;
import java.util.Map;

/** Wire shapes of docs/activity/ACTIVITY_API.md. Times are ISO strings with milliseconds ({@link ActivityHttp#iso}). */
public final class ActivityDtos {

    private ActivityDtos() {}

    /*
     * Nested shapes always write every key (null when unknown), as the contract's examples show. Only a placeholder
     * row is trimmed, and that happens in Item#json below, never by dropping nulls.
     */

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record Author(String id, String name, String username, boolean verified, String avatarUrl) {}

    /** {@code kind}: reel, post, research or question. */
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record Content(String id, String kind, String caption, String thumbUrl, Double aspect, Long durationMs,
                          Author author) {}

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record View(int count, long watchMs, boolean completed) {}

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record CommentRef(String id, String text, String postId, String parentId) {}

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record SearchRef(String term, String kind) {}

    /**
     * One row. Build it only through {@link #available} or {@link #unavailable}. On the wire ({@link #json}) an
     * available row has all eight keys, with {@code content}, {@code view}, {@code comment} and {@code search} null
     * when they do not apply. An unavailable row has {@code id}, {@code category}, {@code at} and
     * {@code available:false} and nothing else; a comment row adds only the user's own comment id and text (edge
     * case 37).
     */
    public record Item(String id, String category, String at, boolean available,
                       Content content, View view, CommentRef comment, SearchRef search) {

        public static Item available(String id, ActivityCategory c, java.time.Instant at,
                                     Content content, View view, CommentRef comment, SearchRef search) {
            return new Item(id, c.key(), ActivityHttp.iso(at), true, content, view, comment, search);
        }

        public static Item unavailable(String id, ActivityCategory c, java.time.Instant at, CommentRef ownComment) {
            CommentRef kept = ownComment == null ? null : new CommentRef(ownComment.id(), ownComment.text(), null, null);
            return new Item(id, c.key(), ActivityHttp.iso(at), false, null, null, kept, null);
        }

        @com.fasterxml.jackson.annotation.JsonValue
        public Object json() {
            if (available) return new AvailableJson(id, category, at, true, content, view, comment, search);
            return new PlaceholderJson(id, category, at, false,
                    comment == null ? null : new OwnCommentJson(comment.id(), comment.text()));
        }
    }

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record AvailableJson(String id, String category, String at, boolean available,
                                Content content, View view, CommentRef comment, SearchRef search) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record PlaceholderJson(String id, String category, String at, boolean available, OwnCommentJson comment) {}

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record OwnCommentJson(String id, String text) {}

    public record Page(List<Item> items,
                       @JsonInclude(JsonInclude.Include.ALWAYS) String nextCursor,
                       String serverTime) {}

    public record Summary(Map<String, Long> counts, long countCap, boolean historyPaused,
                          @JsonInclude(JsonInclude.Include.ALWAYS) Integer autoDeleteDays,
                          String serverTime) {}

    public record Settings(boolean historyPaused,
                           @JsonInclude(JsonInclude.Include.ALWAYS) Integer autoDeleteDays) {
        public static final Settings DEFAULT = new Settings(false, null);
    }

    /** One client view event (brief 11.2). Every field is validated on the server; bad events are dropped. */
    public record Event(String eventId, String contentType, String contentId, Long watchMs, Long durationMs,
                        Boolean completed, String at) {}

    public record EventBatch(List<Event> events) {}
}
