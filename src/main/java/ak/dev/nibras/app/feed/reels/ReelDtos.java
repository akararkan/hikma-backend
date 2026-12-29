package ak.dev.nibras.app.feed.reels;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Wire shapes of the Reels engine (spec §24.2). Everything the server decides — social context,
 * reason codes, wellbeing advice — is output only: the client never sends ranking scores,
 * actor lists or story types (§24.3).
 */
public final class ReelDtos {

    private ReelDtos() { }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Creator(UUID id, String displayName, String avatarUrl, boolean viewerFollows) { }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Video(String hlsUrl, String url, long durationMs, String posterUrl) { }

    /** Raw counts; {@code saves}/{@code reposts} were added for the Reels viewer (docs/feed/REELS_VIEWER.md). */
    public record Counts(long likes, long comments, long shares, long saves, long reposts) {
        public Counts(long likes, long comments, long shares) { this(likes, comments, shares, 0, 0); }
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Person(UUID userId, String displayName, String avatarUrl) { }

    /**
     * The friend strip: "Sara and 2 others you follow liked this" (§14.8). Only ever built from privacy-filtered actions.
     * {@code headline} is the same localized line the post feed sends ({@code i18nKey} + {@code params}, keys
     * {@code social.reel.<action>.one|two|many} from {@code GET /api/v1/feed/i18n}); the client renders it in the reader's language.
     */
    public record SocialContext(String primaryAction, List<Person> actors, int totalActorCount,
                                ak.dev.nibras.app.feed.api.FeedDtos.HeadlineDto headline) {
        public SocialContext(String primaryAction, List<Person> actors, int totalActorCount) { this(primaryAction, actors, totalActorCount, null); }
    }

    /** One Reel as the player needs it (§24.2 {@code items[]}). */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record ReelCard(UUID reelId, Creator creator, Video video, List<String> captionsAvailable,
                           String language, String text, Counts counts, boolean likedByMe, boolean savedByMe,
                           SocialContext socialContext, List<String> reasonCodes, Instant createdAt,
                           /** Reels viewer fields (spec §9.1), flattened beside the legacy ones; null until enriched. */
                           @com.fasterxml.jackson.annotation.JsonUnwrapped
                           ak.dev.nibras.app.feed.reels.viewer.ReelViewerDtos.ReelItemExt ext) {

        public ReelCard(UUID reelId, Creator creator, Video video, List<String> captionsAvailable, String language,
                        String text, Counts counts, boolean likedByMe, boolean savedByMe, SocialContext socialContext,
                        List<String> reasonCodes, Instant createdAt) {
            this(reelId, creator, video, captionsAvailable, language, text, counts, likedByMe, savedByMe, socialContext,
                    reasonCodes, createdAt, null);
        }

        public ReelCard withViewer(Counts c, List<String> captions, boolean liked, boolean saved,
                                   ak.dev.nibras.app.feed.reels.viewer.ReelViewerDtos.ReelItemExt e) {
            return new ReelCard(reelId, creator, video, captions, language, text, c, liked, saved, socialContext,
                    reasonCodes, createdAt, e);
        }
    }

    /** Wellbeing guardrails (§14.10). */
    public record Wellbeing(boolean takeBreak, boolean lateNight, boolean suppressAutoplay, int breakAfterMinutes,
                            int continuousMinutes) { }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record BatchResponse(String batchId, String sessionId, List<ReelCard> items, List<UUID> prefetch,
                                String nextCursor, boolean allCaughtUp, Wellbeing wellbeing, boolean cached,
                                long tookMs) { }

    public record FriendsResponse(List<ReelCard> items, String nextCursor) { }

    // ── client events (§14.11) ───────────────────────────────────────────────

    /**
     * One client event. Only raw observations are accepted ({@code watchMs}, {@code durationMs}, …):
     * qualified / fast-skip / completed are derived on the server (see {@link ReelEventRules}).
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record ReelEvent(String eventId, String type, UUID reelId, String sessionId, String feedRequestId,
                            Instant at, Integer position, Integer visiblePct, Integer dwellMs, Boolean autoplay,
                            Boolean muted, Integer mark, Integer loopCount, Integer watchMs, Integer durationMs,
                            String exitReason, Integer stallMs, String interaction, String feedback,
                            String reason) { }

    public record EventsRequest(List<ReelEvent> events) { }

    public record EventsAck(int accepted, int ignored, int duplicates) { }

    /** Internal queue message — event plus the authenticated viewer (never taken from the client). */
    public record QueuedEvent(UUID userId, ReelEvent event, boolean trusted, Instant receivedAt, int schemaVersion) { }
}
