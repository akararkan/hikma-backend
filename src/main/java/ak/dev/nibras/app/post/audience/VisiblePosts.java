package ak.dev.nibras.app.post.audience;

import ak.dev.nibras.app.post.cassandra.entity.PostByIdEntity;
import ak.dev.nibras.app.post.cassandra.repository.PostByIdRepository;
import ak.dev.nibras.app.user.privacy.PrivateAccounts;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.*;
import java.util.function.Function;

/**
 * The full "may this viewer see these posts?" check for routes that serve raw index rows (hashtag, sound and tag
 * pages, mention lists, a post's media list) instead of going through {@code PostHydrator}. A post passes when it
 * exists, is published (its author also sees their own held posts, never deleted ones), is not by a private account
 * the viewer may not see, and the viewer is in the author's audience ({@link PostAudience}).
 *
 * <p>One bulk read of the canonical posts per page. Fails closed: when a lookup fails, nothing on the page passes.</p>
 */
@Slf4j
@Component
public class VisiblePosts {

    private static final String DELETED = "DELETED";

    private final PostByIdRepository posts;
    private final PostAudience audience;
    private PrivateAccounts privateAccounts = PrivateAccounts.NONE;

    public VisiblePosts(PostByIdRepository posts, PostAudience audience) {
        this.posts = posts;
        this.audience = audience;
    }

    @Autowired(required = false)
    public void setPrivateAccounts(PrivateAccounts privateAccounts) {
        if (privateAccounts != null) this.privateAccounts = privateAccounts;
    }

    /** Of these post ids, the ones {@code viewer} (null = signed out) may see. */
    public Set<UUID> visibleAmong(UUID viewer, Collection<UUID> postIds) {
        if (postIds == null || postIds.isEmpty()) return Set.of();
        try {
            Set<UUID> ids = new LinkedHashSet<>(postIds);
            ids.remove(null);
            if (ids.isEmpty()) return Set.of();
            List<PostByIdEntity> found = new ArrayList<>();
            posts.findAllById(ids).forEach(found::add);
            Set<UUID> authors = new HashSet<>();
            for (PostByIdEntity p : found) if (p.getAuthorId() != null) authors.add(p.getAuthorId());
            Set<UUID> privateHidden = authors.isEmpty() ? Set.of() : privateAccounts.hiddenFor(viewer, authors);
            Set<UUID> outside = audience.hiddenAmong(viewer, found,
                    PostByIdEntity::getId, PostByIdEntity::getAuthorId, PostByIdEntity::getVisibility);
            Set<UUID> ok = new HashSet<>();
            for (PostByIdEntity p : found) {
                boolean own = viewer != null && viewer.equals(p.getAuthorId());
                String st = p.getStatus();
                boolean live = own ? !DELETED.equalsIgnoreCase(String.valueOf(st))
                                   : st == null || "PUBLISHED".equalsIgnoreCase(st);
                if (live && !privateHidden.contains(p.getAuthorId()) && !outside.contains(p.getId())) ok.add(p.getId());
            }
            return ok;
        } catch (Exception e) {
            log.warn("[POST-AUDIENCE] visibility lookup failed, hiding the page: {}", e.getMessage());
            return Set.of();                                     // fail closed
        }
    }

    public boolean isVisible(UUID viewer, UUID postId) {
        return postId != null && visibleAmong(viewer, List.of(postId)).contains(postId);
    }

    /** The rows whose post {@code viewer} may see, in their order. Rows that name no post are kept ({@code postOf} null). */
    public <T> List<T> filter(UUID viewer, List<T> rows, Function<T, UUID> postOf) {
        if (rows == null || rows.isEmpty()) return rows == null ? List.of() : rows;
        Set<UUID> ids = new HashSet<>();
        for (T r : rows) { UUID id = postOf.apply(r); if (id != null) ids.add(id); }
        Set<UUID> ok = visibleAmong(viewer, ids);
        List<T> out = new ArrayList<>(rows.size());
        for (T r : rows) { UUID id = postOf.apply(r); if (id == null || ok.contains(id)) out.add(r); }
        return out;
    }
}
