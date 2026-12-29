package ak.dev.nibras.app.post.audience;

import ak.dev.nibras.app.user.privacy.AccountPrivacyStore;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;

/**
 * Who may see a post, by the audience its author picked when posting (2026-12-26: "Only me" and "Followers"
 * were stored but not enforced on the post page or the profile list).
 *
 * <ul>
 *   <li>The author always sees their own post.</li>
 *   <li>{@code PUBLIC}: anyone (private accounts and blocks are decided elsewhere, before this).</li>
 *   <li>{@code FOLLOWERS_ONLY}: only people who follow the author.</li>
 *   <li>{@code ONLY_ME}: nobody else.</li>
 * </ul>
 *
 * <p>Fails closed: an unknown audience value counts as {@code ONLY_ME}, and when the follow lookup fails a
 * followers-only post is hidden from everyone but its author. The same rule the ranked feed applies in
 * {@code EligibilityService.deny} and sharing applies in {@code ShareableContentService.canSee}, so a post is
 * never visible on one screen and hidden on another.</p>
 */
@Slf4j
@Component
public class PostAudience {

    /** Of {@code authors}, the ones {@code viewer} follows (approved follows only). */
    @FunctionalInterface
    public interface FollowGraph {
        Set<UUID> followedAmong(UUID viewer, Collection<UUID> authors);
    }

    public enum Audience { PUBLIC, FOLLOWERS, ONLY_ME }

    /**
     * For code built without the follow graph (unit tests that wire a hydrator by hand): the rule still holds,
     * and with no follow data a followers-only post shows to its author alone. Never a fail-open default.
     */
    public static final PostAudience WITHOUT_FOLLOWS = new PostAudience((viewer, authors) -> Set.of());

    private final FollowGraph follows;

    @Autowired
    public PostAudience(AccountPrivacyStore store) {
        this(store::followedAmong);
    }

    public PostAudience(FollowGraph follows) {
        this.follows = follows;
    }

    /** The audience a stored visibility value means. Blank is the old default (public); anything unknown is private. */
    public static Audience of(String visibility) {
        if (visibility == null || visibility.isBlank()) return Audience.PUBLIC;
        return switch (visibility.trim().toUpperCase(Locale.ROOT)) {
            case "PUBLIC", "EVERYONE" -> Audience.PUBLIC;
            case "FOLLOWERS_ONLY", "FOLLOWERS", "FRIENDS", "FRIENDS_ONLY" -> Audience.FOLLOWERS;
            default -> Audience.ONLY_ME;          // ONLY_ME, PRIVATE, and any value we do not know
        };
    }

    /** The pure rule. */
    public static boolean allows(UUID viewer, UUID author, String visibility, boolean viewerFollowsAuthor) {
        if (viewer != null && viewer.equals(author)) return true;
        return switch (of(visibility)) {
            case PUBLIC -> true;
            case FOLLOWERS -> viewer != null && viewerFollowsAuthor;
            case ONLY_ME -> false;
        };
    }

    /** May {@code viewer} (null = signed out) see a post by {@code author} with this visibility? */
    public boolean canSee(UUID viewer, UUID author, String visibility) {
        if (viewer != null && viewer.equals(author)) return true;
        Audience a = of(visibility);
        if (a == Audience.PUBLIC) return true;
        if (a == Audience.ONLY_ME || viewer == null || author == null) return false;
        return followed(viewer, List.of(author)).contains(author);
    }

    /**
     * Of these posts, the ids {@code viewer} may NOT see. One follow query for the whole page, and only when the
     * page holds a followers-only post by someone else.
     */
    public <T> Set<UUID> hiddenAmong(UUID viewer, Collection<T> posts,
                                     Function<T, UUID> id, Function<T, UUID> author, Function<T, String> visibility) {
        if (posts == null || posts.isEmpty()) return Set.of();
        Set<UUID> followersOnlyAuthors = new HashSet<>();
        for (T p : posts) {
            UUID a = author.apply(p);
            if (p == null || (viewer != null && viewer.equals(a))) continue;
            if (viewer != null && a != null && of(visibility.apply(p)) == Audience.FOLLOWERS) followersOnlyAuthors.add(a);
        }
        Set<UUID> followed = followersOnlyAuthors.isEmpty() ? Set.of() : followed(viewer, followersOnlyAuthors);
        Set<UUID> hidden = new HashSet<>();
        for (T p : posts) {
            if (p == null) continue;
            UUID a = author.apply(p);
            if (!allows(viewer, a, visibility.apply(p), a != null && followed.contains(a))) hidden.add(id.apply(p));
        }
        return hidden;
    }

    private Set<UUID> followed(UUID viewer, Collection<UUID> authors) {
        try {
            Set<UUID> s = follows.followedAmong(viewer, authors);
            return s == null ? Set.of() : s;
        } catch (Exception e) {
            log.warn("[POST-AUDIENCE] follow lookup failed, followers-only posts stay hidden: {}", e.getMessage());
            return Set.of();                      // fail closed
        }
    }
}
