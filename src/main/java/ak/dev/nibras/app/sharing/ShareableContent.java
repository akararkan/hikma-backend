package ak.dev.nibras.app.sharing;

import java.util.UUID;

/**
 * A content item as seen by ONE viewer (or by an anonymous crawler when {@code viewer == null}). Built only from
 * approved, public-safe metadata; nothing here ever carries an unapproved derivative URL.
 */
public record ShareableContent(
        ShareContentType type,
        UUID id,                 // post/reel/story id, or the profile owner's user id (null for TAG)
        String tag,              // TAG only
        boolean found,
        boolean approved,
        ShareMatrix.Visibility visibility,
        UUID authorId,
        String authorUsername,
        String authorFullName,
        String authorAvatar,
        String caption,          // ≤ 140 chars
        String thumbnailUrl,     // approved derivative only
        Integer width,
        Integer height,
        Double aspectRatio,
        Long durationMs,
        Integer carouselCount,
        boolean sharingAllowed,
        boolean storyReshareAllowed,
        boolean viewerIsOwner,
        boolean viewerCanSee,
        boolean publicToAnyone,  // approved + PUBLIC + author not private + not held: safe for crawlers
        ShareMatrix.Unavailable unavailable) {

    public static ShareableContent unavailable(ShareContentType type, UUID id, ShareMatrix.Unavailable why) {
        return new ShareableContent(type, id, null, false, false, ShareMatrix.Visibility.ONLY_ME, null, null, null, null,
                null, null, null, null, null, null, null, false, false, false, false, false, why);
    }

    public boolean available() { return found && approved && viewerCanSee && unavailable == null; }
}
