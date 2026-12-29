package ak.dev.nibras.app.feed.reels.viewer;

import ak.dev.nibras.app.feed.reels.ReelDtos.ReelCard;
import ak.dev.nibras.app.feed.reels.ReelEngineService;
import ak.dev.nibras.app.post.cassandra.entity.SaveByUserEntity;
import ak.dev.nibras.app.post.cassandra.service.PostHydrator;
import ak.dev.nibras.app.post.dto.PostResponse;
import ak.dev.nibras.app.user.entity.User;
import com.fasterxml.jackson.annotation.JsonInclude;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.time.Instant;
import java.util.*;

/**
 * Save collections (docs/feed/REELS_VIEWER.md "v2 extras" §B). Private to their owner: every path is the caller's own.
 * The default bucket "All saved" has {@code name: null} and is addressed as {@code /_all}.
 */
@RestController
@RequestMapping("/api/v1/me/collections")
public class SaveCollectionController {

    static final String ALL = "_all";

    private final SaveCollectionService collections;
    private final PostHydrator hydrator;
    private final ReelEngineService engine;

    public SaveCollectionController(SaveCollectionService collections, PostHydrator hydrator, ReelEngineService engine) {
        this.collections = collections; this.hydrator = hydrator; this.engine = engine;
    }

    public record CollectionBody(String name) { }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record CollectionItem(String type, UUID id, Instant savedAt, String collection, ReelCard reel, PostResponse post) { }

    public record ItemsPage(List<CollectionItem> items, String nextCursor) { }

    @GetMapping
    public List<SaveCollectionService.CollectionInfo> list(@AuthenticationPrincipal User user) {
        return collections.list(me(user));
    }

    @PostMapping
    public ResponseEntity<SaveCollectionService.CollectionInfo> create(@RequestBody CollectionBody body, @AuthenticationPrincipal User user) {
        return ResponseEntity.status(HttpStatus.CREATED).body(collections.create(me(user), body == null ? null : body.name()));
    }

    @PatchMapping("/{name}")
    public SaveCollectionService.CollectionInfo rename(@PathVariable String name, @RequestBody CollectionBody body,
                                                       @AuthenticationPrincipal User user) {
        return collections.rename(me(user), name, body == null ? null : body.name());
    }

    @DeleteMapping("/{name}")
    public ResponseEntity<Void> delete(@PathVariable String name, @RequestParam(defaultValue = "false") boolean deleteItems,
                                       @AuthenticationPrincipal User user) {
        collections.delete(me(user), name, deleteItems);
        return ResponseEntity.noContent().build();
    }

    /** Moves an already-saved post or reel into this collection ({@code _all} = back to the default bucket). */
    @PutMapping("/{name}/items/{postId}")
    public ResponseEntity<Void> move(@PathVariable String name, @PathVariable UUID postId, @AuthenticationPrincipal User user) {
        collections.move(me(user), postId, ALL.equals(name) ? null : name);
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/{name}/items")
    public ItemsPage items(@PathVariable String name, @RequestParam(required = false) String cursor,
                           @RequestParam(defaultValue = "20") int limit, @AuthenticationPrincipal User user) {
        UUID viewer = me(user);
        Instant after = null;
        if (cursor != null && !cursor.isBlank()) {
            try { after = Instant.parse(cursor.trim()); }
            catch (Exception e) { throw new ReelViewerException(HttpStatus.BAD_REQUEST, "CURSOR_INVALID", "Invalid cursor."); }
        }
        boolean all = ALL.equals(name);
        List<SaveByUserEntity> rows = collections.items(viewer, all ? null : name, all, after, limit);
        Map<UUID, PostResponse> posts = new HashMap<>();
        for (PostResponse p : hydrator.hydrateSavedPosts(rows)) posts.put(p.id(), p);   // hard-deleted posts drop out
        List<CollectionItem> out = new ArrayList<>(rows.size());
        for (SaveByUserEntity r : rows) {
            PostResponse p = posts.get(r.getPostId());
            if (p == null) continue;
            if ("REEL".equalsIgnoreCase(p.postType())) {
                Optional<ReelCard> reel = Optional.empty();
                try { reel = engine.single(viewer, r.getPostId()); } catch (Exception ignored) { /* hidden → dropped */ }
                if (reel.isEmpty()) continue;                         // hidden, held, blocked: never listed (spec golden rule)
                out.add(new CollectionItem("REEL", r.getPostId(), r.getCreatedAt(), blankToNull(r.getCollectionName()), reel.get(), null));
            } else {
                out.add(new CollectionItem("POST", r.getPostId(), r.getCreatedAt(), blankToNull(r.getCollectionName()), null, p));
            }
        }
        String next = rows.size() < Math.max(1, Math.min(limit, 50)) ? null : rows.get(rows.size() - 1).getCreatedAt().toString();
        return new ItemsPage(out, next);
    }

    private static String blankToNull(String s) { return s == null || s.isBlank() ? null : s; }

    private static UUID me(User user) {
        if (user == null) throw new ReelViewerException(HttpStatus.UNAUTHORIZED, "AUTH_REQUIRED", "Sign in to continue.");
        return user.getId();
    }
}
