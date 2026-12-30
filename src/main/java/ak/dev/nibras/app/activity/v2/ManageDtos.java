package ak.dev.nibras.app.activity.v2;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonValue;

import java.util.List;
import java.util.Map;

/**
 * Wire shapes of the manage tabs (docs/activity-manage/PHASE0_REPORT.md section 6.1, docs/activity/ACTIVITY_API.md "Manage").
 * Times are ISO strings with milliseconds ({@link ActivityHttp#iso}). Nothing here carries a user id: the owner is the token.
 */
public final class ManageDtos {

    private ManageDtos() {}

    /**
     * One row of a manage list. {@code key} is {@code kind:id}, used only to drop a duplicate inside a page; the wire form is
     * {@code json} (a map in the order of the contract's examples).
     */
    public record Item(String key, Map<String, Object> json) {
        @JsonValue
        public Map<String, Object> json() { return json; }
    }

    public record Page(List<Item> items,
                       @JsonInclude(JsonInclude.Include.ALWAYS) String nextCursor,
                       String serverTime) {}

    public record Summary(Map<String, Long> counts, long countCap, String serverTime) {}

    /** Own post, reel or story, in the Posts tab. */
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record PostContent(String id, String kind, String caption, String thumbUrl, Double aspect, Long durationMs,
                              int mediaCount, String expiresAt) {}

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record CommentBody(String id, String text, String postId, String parentId) {}

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record LikedCommentBody(String id, String text, String postId) {}

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record OwnCommentBody(String id, String text) {}

    // ── requests ─────────────────────────────────────────────────────────────

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record IdsRequest(List<String> ids) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record LikeRef(String id, String kind, String likedAt) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record LikesRequest(List<LikeRef> items) {}

    // ── bulk answers: counts and ids the caller sent, never any text ─────────

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record BulkResult(int done, int skipped, List<String> doneIds, List<String> restorableIds) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record LikeDone(String id, String kind, String likedAt) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record LikeBulkResult(int done, int skipped, List<LikeDone> doneItems) {}
}
