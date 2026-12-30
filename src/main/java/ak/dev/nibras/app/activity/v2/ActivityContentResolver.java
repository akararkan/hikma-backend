package ak.dev.nibras.app.activity.v2;

import ak.dev.nibras.app.activity.dto.ReelViewResponse;
import ak.dev.nibras.app.post.cassandra.entity.PostByIdEntity;
import ak.dev.nibras.app.post.cassandra.repository.PostByIdRepository;
import ak.dev.nibras.app.post.cassandra.service.PostHydrator;
import ak.dev.nibras.app.post.dto.AuthorSummary;
import ak.dev.nibras.app.post.dto.FeedItemResponse;
import ak.dev.nibras.app.post.dto.PostMediaDto;
import ak.dev.nibras.app.user.entity.User;
import ak.dev.nibras.app.user.repository.UserBlockRepository;
import ak.dev.nibras.app.user.repository.UserRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.*;

/**
 * Turns post ids into Your Activity content, or into "unavailable" (privacy rule 4).
 *
 * <p>Availability is the same servable / private-account gate every list uses ({@link PostHydrator#hydrateByIds}, which
 * drops ids that are gone, deleted, removed, pending or by a private account the viewer may not see), plus two checks
 * that list does not make: an author in a block relationship with the viewer, and an author whose account is deleted.
 * Every lookup fails closed. An unavailable id keeps its raw {@code posts_by_id} row (when there is one) for the
 * server's own use, e.g. the likes type filter; none of it is ever sent.</p>
 *
 * <p>Must run on the request thread: the hydrator reads the viewer from the security context.</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class ActivityContentResolver {

    static final int CAPTION_MAX = 160;

    /** @param post the raw row, possibly unservable (server-side use only); @param content null = unavailable. */
    public record Resolved(PostByIdEntity post, ActivityDtos.Content content) {
        public boolean available() { return content != null; }

        /** reel / post from the stored post type; null when the post row is gone. */
        public String kind() { return post == null ? null : kindOf(post.getPostType()); }
    }

    private final PostHydrator        hydrator;
    private final PostByIdRepository  postRepo;
    private final UserBlockRepository blocks;
    private final UserRepository      users;

    public Map<UUID, Resolved> resolve(UUID viewerId, Collection<UUID> postIds) {
        Set<UUID> ids = distinct(postIds);
        if (ids.isEmpty()) return Map.of();

        Map<UUID, PostByIdEntity> rows = new HashMap<>();
        postRepo.findAllById(ids).forEach(p -> rows.put(p.getId(), p));
        Map<UUID, FeedItemResponse> available = available(viewerId, ids);

        Map<UUID, Resolved> out = new LinkedHashMap<>();
        for (UUID id : ids) {
            FeedItemResponse f = available.get(id);
            out.put(id, new Resolved(rows.get(id), f != null ? toContent(f, rows.get(id)) : null));
        }
        return out;
    }

    /**
     * Reel-watch history rows (GET /users/me/reels/watched): the summary of each reel the viewer may still see, keyed
     * by post id. A reel that is gone, held, private, blocked or by a deleted account has no entry, so the caller sends
     * its id and nothing else. Same gate as {@link #resolve}; same request-thread rule.
     */
    public Map<UUID, ReelViewResponse.ReelSummary> reelSummaries(UUID viewerId, Collection<UUID> postIds) {
        Set<UUID> ids = distinct(postIds);
        if (ids.isEmpty()) return Map.of();
        Map<UUID, ReelViewResponse.ReelSummary> out = new HashMap<>();
        available(viewerId, ids).forEach((id, f) -> out.put(id, toReelSummary(f)));
        return out;
    }

    /**
     * Which of these posts the viewer may see right now, without building any content: the hydrator's servable gate
     * ({@link PostHydrator#servableIds}) plus the two checks {@link #available} adds (block in either direction, author
     * active). Chunks of 100 ids. For the tab counts, which must not cost a full hydration per row. Fails closed.
     */
    public Set<UUID> availableIds(UUID viewerId, Collection<UUID> postIds) {
        Set<UUID> ids = distinct(postIds);
        Set<UUID> out = new LinkedHashSet<>();
        List<UUID> all = new ArrayList<>(ids);
        for (int i = 0; i < all.size(); i += 100) {
            List<UUID> chunk = all.subList(i, Math.min(all.size(), i + 100));
            Map<UUID, UUID> servable = hydrator.servableIds(viewerId, chunk);      // post id -> author id
            if (servable.isEmpty()) continue;
            Set<UUID> authorIds = new HashSet<>(servable.values());
            authorIds.remove(null);
            Set<UUID> blocked = blockedAmong(viewerId, authorIds);
            Set<UUID> active = activeAmong(authorIds);
            servable.forEach((postId, authorId) -> {
                if (authorId != null && !blocked.contains(authorId) && active.contains(authorId)) out.add(postId);
            });
        }
        return out;
    }

    private static Set<UUID> distinct(Collection<UUID> postIds) {
        Set<UUID> ids = new LinkedHashSet<>();
        if (postIds != null) for (UUID id : postIds) if (id != null) ids.add(id);
        return ids;
    }

    /** The posts among {@code ids} this viewer may see: servable, author not blocked either way, author active. */
    private Map<UUID, FeedItemResponse> available(UUID viewerId, Set<UUID> ids) {
        Map<UUID, FeedItemResponse> served = new HashMap<>();
        for (FeedItemResponse f : hydrator.hydrateByIds(new ArrayList<>(ids))) {
            if (f != null && f.id() != null) served.put(f.id(), f);
        }

        Set<UUID> authorIds = new HashSet<>();
        for (FeedItemResponse f : served.values()) if (f.authorId() != null) authorIds.add(f.authorId());
        Set<UUID> blocked = blockedAmong(viewerId, authorIds);
        Set<UUID> active = activeAmong(authorIds);

        served.values().removeIf(f -> f.authorId() == null
                || blocked.contains(f.authorId()) || !active.contains(f.authorId()));
        return served;
    }

    /**
     * The video address is sent only for a first item that is a video cleared by moderation (fail closed: a missing
     * status is not approved). The still follows {@link #thumbOf}, without the stored-row fallback.
     */
    static ReelViewResponse.ReelSummary toReelSummary(FeedItemResponse f) {
        List<PostMediaDto> media = f.media();
        PostMediaDto first = media == null || media.isEmpty() ? null : media.get(0);
        boolean video = first != null && "VIDEO".equalsIgnoreCase(first.type());
        boolean approved = first != null && PostMediaDto.APPROVED.equals(first.status()) && first.url() != null;
        AuthorSummary a = f.author();
        return ReelViewResponse.ReelSummary.builder()
                .id(f.id())
                .textPreview(snippet(f.textPreview(), CAPTION_MAX))
                .thumbnailUrl(approved ? thumbOf(first, video, null) : null)
                .mediaUrl(approved && video ? first.url() : null)
                .durationSeconds(video ? first.durationSeconds() : null)
                .author(a == null ? null : ReelViewResponse.AuthorSummary.builder()
                        .id(a.id()).username(a.username()).fullName(a.fullName()).avatarUrl(a.profileImage()).build())
                .build();
    }

    private Set<UUID> blockedAmong(UUID viewerId, Set<UUID> authorIds) {
        Set<UUID> others = new HashSet<>(authorIds);
        if (viewerId != null) others.remove(viewerId);
        if (viewerId == null || others.isEmpty()) return Set.of();
        try {
            return new HashSet<>(blocks.findBlockedAmong(viewerId, others));
        } catch (RuntimeException e) {
            log.warn("[ACTIVITY] block check failed, treating {} authors as unavailable: {}", others.size(),
                    e.getClass().getSimpleName());
            return others;                                       // fail closed
        }
    }

    private Set<UUID> activeAmong(Set<UUID> authorIds) {
        if (authorIds.isEmpty()) return Set.of();
        try {
            Set<UUID> out = new HashSet<>();
            for (User u : users.findActiveByIdIn(authorIds)) out.add(u.getId());
            return out;
        } catch (RuntimeException e) {
            log.warn("[ACTIVITY] author check failed, treating {} authors as unavailable: {}", authorIds.size(),
                    e.getClass().getSimpleName());
            return Set.of();                                     // fail closed
        }
    }

    static ActivityDtos.Content toContent(FeedItemResponse f, PostByIdEntity row) {
        List<PostMediaDto> media = f.media();
        PostMediaDto first = media == null || media.isEmpty() ? null : media.get(0);
        boolean video = first != null && "VIDEO".equalsIgnoreCase(first.type());
        AuthorSummary a = f.author();
        ActivityDtos.Author author = a == null ? null : new ActivityDtos.Author(
                String.valueOf(a.id()),
                a.fullName() == null || a.fullName().isBlank() ? a.username() : a.fullName(),
                a.username(), a.verified(), a.profileImage());
        return new ActivityDtos.Content(
                String.valueOf(f.id()),
                kindOf(f.postType()),
                snippet(f.textPreview(), CAPTION_MAX),
                thumbOf(first, video, row),
                first == null ? null : first.aspectRatio(),
                video ? first.durationMs() : null,
                author);
    }

    /**
     * A still image for the row: the media's thumbnail variant, a video's poster frame, or the image itself. Never a
     * video file, and nothing for a quarantined asset (the hydrator hands out no URL for those).
     */
    static String thumbOf(PostMediaDto first, boolean video, PostByIdEntity row) {
        if (first == null || first.url() == null) return null;
        if (first.thumbnailUrl() != null) return first.thumbnailUrl();
        if (video) {
            if (first.posterUrl() != null) return first.posterUrl();
            return row == null ? null : row.getThumbnailUrl();
        }
        return first.url();
    }

    static String kindOf(String postType) {
        return "REEL".equalsIgnoreCase(postType) ? "reel" : "post";
    }

    /** First {@code max} code points, trimmed; never ends in half a surrogate pair. Null for blank text. */
    static String snippet(String s, int max) {
        if (s == null) return null;
        String t = s.strip();
        if (t.isEmpty()) return null;
        if (t.codePointCount(0, t.length()) > max) t = t.substring(0, t.offsetByCodePoints(0, max));
        if (!t.isEmpty() && Character.isHighSurrogate(t.charAt(t.length() - 1))) t = t.substring(0, t.length() - 1);
        return t;
    }
}
