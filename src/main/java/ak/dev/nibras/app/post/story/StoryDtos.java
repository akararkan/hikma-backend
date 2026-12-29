package ak.dev.nibras.app.post.story;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** JSON shapes of docs/stories/STORY_PLAYBACK.md. */
public final class StoryDtos {
    private StoryDtos() { }

    public record LiveProgress(UUID jobId, String kind, String state, int progressPct) { }

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record TrayItem(boolean self, UUID authorId, String handle, String displayName, String avatarUrl, boolean verified,
                           boolean hasStories, int total, int unseenCount, boolean hasUnseen, Instant latestAt,
                           UUID firstUnseenStoryId, boolean closeFriends, String ringState, LiveProgress liveProgress) { }

    public record Tray(Instant generatedAt, List<TrayItem> items) { }

    public record Author(UUID authorId, String handle, String displayName, String avatarUrl, boolean verified, String followState) { }

    public record Media(String url, String hlsUrl, String posterUrl, Map<String, String> variants, Integer width, Integer height,
                        Double aspectRatio, String blurHash, String thumbhash, String dominantColor, boolean processing) { }

    public record Focal(double x, double y) { }

    public record Counts(long views, long reactions, long replies) { }

    public record Item(UUID id, UUID authorId, String type, String storyType, Media media, Integer durationMs, Instant createdAt,
                       Instant expiresAt, boolean seen, String viewerReaction, String text, String fitMode, Focal focal,
                       String altText, String visibility, boolean closeFriendsOnly, String replyPolicy, boolean canReply,
                       boolean allowSave, String moderation, Counts counts) { }

    public record Preload(UUID storyId, String kind, String url, String posterUrl) { }

    public record PreloadHints(List<Preload> nextItems, List<Preload> nextAuthor) { }

    public record Playback(Instant generatedAt, Author author, boolean self, List<Item> items, int firstUnseenIndex,
                           UUID nextAuthorId, UUID prevAuthorId, boolean hasMoreUnseenAfter, PreloadHints preload) { }

    public record SeenRequest(List<UUID> storyIds) { }

    public record SeenResult(int requested, int newlySeen, boolean trayChanged) { }

    public record ReactionRequest(String reaction) { }

    public record ReactionResult(UUID storyId, String reaction, Map<String, Long> counts) { }

    public record ReplyRequest(String text, String clientNonce) { }

    public record ReplyResult(UUID conversationId, long messageId) { }

    public record Viewer(UUID userId, String handle, String displayName, String avatarUrl, Instant viewedAt, String reaction,
                         boolean replied) { }

    public record Viewers(long count, List<Viewer> items, String nextCursor) { }

    public record Insights(long views, long reactions, Map<String, Long> reactionBreakdown, long replies, Instant expiresAt) { }

    public record PatchRequest(String visibility, String replyPolicy, Boolean allowSave) { }

    public record Person(UUID userId, String handle, String displayName, String avatarUrl) { }

    public record Muted(UUID authorId, String handle, String displayName, String avatarUrl, Instant mutedAt) { }
}
