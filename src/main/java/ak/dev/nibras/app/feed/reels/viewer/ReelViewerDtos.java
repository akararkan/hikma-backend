package ak.dev.nibras.app.feed.reels.viewer;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Wire shapes of the Reels viewer (docs/feed/REELS_VIEWER.md). Raw numbers and UTC instants only; clients format. */
public final class ReelViewerDtos {

    private ReelViewerDtos() { }

    public enum FollowState { NONE, FOLLOWING, REQUESTED, FOLLOWS_YOU, MUTUAL, SELF }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Author(UUID id, String handle, String displayName, String avatarUrl, boolean verified,
                         boolean hasActiveStory, FollowState followState) { }

    public record Mention(UUID id, String handle) { }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Sound(UUID id, String title, String authorHandle, boolean hasAudio) { }

    public record CaptionTrack(String language, String label, String url) { }

    /** One HLS variant playlist (or MP4) of the video, lowest rung first (v2 extras §A, Data saver). */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Rendition(int rung, Integer width, Integer height, Long bitrate, String hlsUrl, String mp4Url) { }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Media(String hlsUrl, String mp4Url, String posterUrl, Integer durationSec, String aspect,
                        Integer width, Integer height, String blurhash, String thumbhash,
                        List<CaptionTrack> captionTracks, List<Rendition> renditions, String dataSaverUrl) {
        public Media(String hlsUrl, String mp4Url, String posterUrl, Integer durationSec, String aspect,
                     Integer width, Integer height, String blurhash, String thumbhash, List<CaptionTrack> captionTracks) {
            this(hlsUrl, mp4Url, posterUrl, durationSec, aspect, width, height, blurhash, thumbhash, captionTracks, null, null);
        }
        public Media withRenditions(List<Rendition> list, String saver) {
            return new Media(hlsUrl, mp4Url, posterUrl, durationSec, aspect, width, height, blurhash, thumbhash, captionTracks,
                    list == null || list.isEmpty() ? null : list, saver);
        }
    }

    public record CountsVisible(boolean likes, boolean views) { }

    /** {@code collection}: the save collection the reel is in (null = the default "All saved", or not saved). */
    /** {@code reaction}: the viewer's reaction while liked — LIKE (heart) or LOVE (the fired heart); null when not liked. */
    public record Viewer(boolean liked, boolean saved, boolean reposted, boolean following, String collection, String reaction) {
        public Viewer(boolean liked, boolean saved, boolean reposted, boolean following, String collection) {
            this(liked, saved, reposted, following, collection, null);
        }
        public Viewer(boolean liked, boolean saved, boolean reposted, boolean following) {
            this(liked, saved, reposted, following, null, null);
        }
    }

    public record Permissions(boolean comments, boolean share, boolean download, boolean remix, boolean repost) { }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Social(String label, int count, Object headline) { }

    public record FeaturedComment(UUID commentId, String handle, String text) { }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record RepostedBy(UUID id, String handle, String displayName, Instant repostedAt) { }

    /** "Remix with @authorHandle"; {@code available} is false when the original is gone or hidden from this viewer. */
    public record RemixOf(UUID reelId, UUID authorId, String authorHandle, boolean available) { }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record OwnerStatus(String state, String reasonCategory, Boolean canAppeal, UUID appealMediaId, Instant at) {
        public static OwnerStatus published() { return new OwnerStatus("PUBLISHED", null, null, null, null); }
    }

    /**
     * The spec §9.1 fields that ride beside the legacy card fields (unwrapped into the same JSON object, so
     * {@code GET /reels/feed} items carry both shapes).
     */
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record ReelItemExt(UUID id, Author author, Instant publishedAt, Instant editedAt, String caption,
                              List<String> tags, List<Mention> mentions, Sound sound, Media media,
                              CountsVisible countsVisible, Viewer viewer, Permissions permissions, Social social,
                              FeaturedComment featuredComment, RepostedBy repostedBy, OwnerStatus ownerStatus,
                              RemixOf remixOf, ak.dev.nibras.app.common.security.ContentAccessPolicy.Capabilities capabilities,
                              // edit / delete own posts: additive, omitted from the JSON while null
                              @JsonInclude(JsonInclude.Include.NON_NULL) Long version,
                              @JsonInclude(JsonInclude.Include.NON_NULL) Boolean canEdit) {
        /** The shape before the edit fields. */
        public ReelItemExt(UUID id, Author author, Instant publishedAt, Instant editedAt, String caption,
                           List<String> tags, List<Mention> mentions, Sound sound, Media media,
                           CountsVisible countsVisible, Viewer viewer, Permissions permissions, Social social,
                           FeaturedComment featuredComment, RepostedBy repostedBy, OwnerStatus ownerStatus, RemixOf remixOf,
                           ak.dev.nibras.app.common.security.ContentAccessPolicy.Capabilities capabilities) {
            this(id, author, publishedAt, editedAt, caption, tags, mentions, sound, media, countsVisible, viewer, permissions,
                    social, featuredComment, repostedBy, ownerStatus, remixOf, capabilities, null, null);
        }
        /** The shape before RBAC capabilities were added. */
        public ReelItemExt(UUID id, Author author, Instant publishedAt, Instant editedAt, String caption,
                           List<String> tags, List<Mention> mentions, Sound sound, Media media,
                           CountsVisible countsVisible, Viewer viewer, Permissions permissions, Social social,
                           FeaturedComment featuredComment, RepostedBy repostedBy, OwnerStatus ownerStatus, RemixOf remixOf) {
            this(id, author, publishedAt, editedAt, caption, tags, mentions, sound, media, countsVisible, viewer, permissions,
                    social, featuredComment, repostedBy, ownerStatus, remixOf, null, null, null);
        }
        public ReelItemExt(UUID id, Author author, Instant publishedAt, Instant editedAt, String caption,
                           List<String> tags, List<Mention> mentions, Sound sound, Media media,
                           CountsVisible countsVisible, Viewer viewer, Permissions permissions, Social social,
                           FeaturedComment featuredComment, RepostedBy repostedBy, OwnerStatus ownerStatus) {
            this(id, author, publishedAt, editedAt, caption, tags, mentions, sound, media, countsVisible, viewer, permissions,
                    social, featuredComment, repostedBy, ownerStatus, null, null, null, null);
        }
    }

    // ── actions ─────────────────────────────────────────────────────────────

    public record LikeResult(boolean liked, long likes) { }
    public record SaveResult(boolean saved, long saves) { }
    public record RepostResult(boolean reposted, long reposts) { }
    public record SaveRequest(String collection) { }
    public record ShareRequest(String target, List<UUID> conversationIds, String note) { }
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record ShareResult(long shares, String link, List<UUID> sent, List<UUID> failed, UUID storyId) {
        public ShareResult(long shares, String link, List<UUID> sent, List<UUID> failed) { this(shares, link, sent, failed, null); }
    }
    public record NotInterestedRequest(String scope) { }
    public record NotInterestedResult(String feedbackId, String scope) { }
    /** Report a reel: {@code reason} is a {@code ReportReason} name; {@code details} ≤ 1000 chars (optional). */
    public record ReportRequest(String reason, String details) { }
    /** {@code hidden} = the reel is already gone from this viewer's feeds; {@code canBlock} = offer "Block @creator". */
    public record ReportResult(String reportId, String reason, boolean hidden, boolean canBlock, String creatorId) { }
    public record ReportReasonDto(String code, String i18nKey) { }
    /** Copy link: {@code url} is the public share page, {@code webUrl} opens the web app, {@code appUrl} the mobile app. */
    public record LinkResult(String url, String webUrl, String appUrl) { }
    public record CommentRequest(String text, UUID replyTo) { }
    public record CommentEdit(String text) { }
    public record CommentsPage(List<Map<String, Object>> items, String nextCursor, UUID pinnedCommentId,
                               boolean commentsEnabled, long count) { }

    public record PermissionsPatch(String comments, Boolean share, Boolean remix, Boolean download) {
        public PermissionsPatch(String comments, Boolean share, Boolean remix) { this(comments, share, remix, null); }
    }
    public record ReelPatch(String caption, String coverUrl, Boolean hideLikeCounts, PermissionsPatch permissions,
                            List<String> restrictedWords) { }

    public record RetentionBucket(int fromPct, int toPct, long viewers) { }
    public record Insights(UUID reelId, long views, long qualifiedViews, long totalWatchMs, double avgWatchRatio,
                           double completionRate, long likes, long comments, long shares, long saves, long reposts,
                           long followersGained, List<RetentionBucket> retention, Instant publishedAt) { }

    // ── events ──────────────────────────────────────────────────────────────

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record ViewerEvent(String eventId, String type, UUID reelId, String sessionId, Instant at, Integer watchMs,
                              Integer durationMs, Integer loopCount, Integer ttffMs, String value, Integer position) { }

    public record ViewerEvents(List<ViewerEvent> events) { }
}
