package ak.dev.nibras.app.guest.api;

import java.util.List;

/**
 * The public (guest) response shapes. Each record is an ALLOW-LIST: a field is here because docs/guest/BRIEF.md section 5.3 lists it
 * (plus the documented media extras). Nothing is copied from an entity or a row, so a new column can never leak by accident.
 * The profile shape is {@code GuestRules.PublicProfile} (exactly 9 keys).
 */
public final class GuestDtos {

    private GuestDtos() { }

    public record AuthorCard(String id, String username, String displayName, String avatarUrl, boolean verified) { }

    public record MediaItem(int position, String kind, String url, Integer width, Integer height, Integer durationMs,
                            String thumbnailUrl, String hlsUrl) { }

    public record TagItem(String tag, String displayName) { }

    /** A post or a reel. In a reels page {@code media} holds the first file only (ReelCard). */
    public record PostCard(String id, String kind, String caption, String language, long likeCount, long commentCount,
                           String publishedAt, boolean indexable, List<MediaItem> media, List<TagItem> tags, AuthorCard author) { }

    /**
     * The public profile: the 9 fields of {@code GuestRules.PublicProfile} (docs/guest/BRIEF.md 5.3) plus {@code indexable} (search engines may index it),
     * which the server-side renderer needs for robots and the sitemap decision.
     */
    public record ProfileCard(String id, String username, String displayName, String avatarUrl, String bio, boolean verified,
                              long followersCount, long followingCount, long postsCount, boolean indexable) { }

    public record Comment(String id, String body, String createdAt, AuthorCard author) { }

    public record Page<T>(List<T> items, String next) { }

    public record PersonItem(String id, String username, String displayName, String avatarUrl, boolean verified, long followersCount) { }

    public record TagCount(String tag, String displayName, long postCount) { }

    public record Items<T>(List<T> items) { }
}
