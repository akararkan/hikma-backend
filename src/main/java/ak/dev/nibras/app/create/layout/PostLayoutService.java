package ak.dev.nibras.app.create.layout;

import ak.dev.nibras.app.common.exception.AppException;
import ak.dev.nibras.app.common.exception.BadRequestException;
import ak.dev.nibras.app.create.CreateProperties;
import ak.dev.nibras.app.create.job.PublishJobDtos.Focal;
import ak.dev.nibras.app.media.service.MediaVariantHydrator;
import ak.dev.nibras.app.post.cassandra.entity.PostByIdEntity;
import ak.dev.nibras.app.post.cassandra.service.CassandraPostService;
import ak.dev.nibras.app.post.cassandra.service.PostHydrator;
import ak.dev.nibras.app.post.dto.PostLayoutDto;
import ak.dev.nibras.app.post.dto.PostResponse;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Edits how a PUBLISHED post's media is framed ({@code PATCH /api/v1/posts/{id}/layout}, docs/create/CREATE_FLOW.md 7.3). Display
 * instructions only: no re-upload and no re-review, because nothing about the media changes. Owner only; anyone else gets a plain 404.
 */
@Service
public class PostLayoutService {

    public record ItemPatch(Integer position, String fitMode, Focal focal, String altText) { }
    /** {@code arrangement}: GRID / MOSAIC tiles — {@code COLUMNS}, {@code ROWS} or {@code AUTO}; absent = keep the stored one. */
    public record LayoutPatch(String mode, String frameMode, List<ItemPatch> items, String arrangement) {
        public LayoutPatch(String mode, String frameMode, List<ItemPatch> items) { this(mode, frameMode, items, null); }
    }

    private static final Set<String> FITS = Set.of("FIT", "FILL", "EXPAND", "PAN");

    private final CassandraPostService posts;
    private final PostHydrator hydrator;
    private final MediaVariantHydrator variants;
    private final LayoutService layouts;
    private final PostLayoutStore store;
    private final CreateProperties props;

    public PostLayoutService(CassandraPostService posts, PostHydrator hydrator, MediaVariantHydrator variants, LayoutService layouts,
                             PostLayoutStore store, CreateProperties props) {
        this.posts = posts; this.hydrator = hydrator; this.variants = variants; this.layouts = layouts; this.store = store; this.props = props;
    }

    /**
     * Checks a layout patch without writing anything, as it would apply to the post after {@code removedIndex} (-1: none) has been
     * removed. Throws the same 400 {@code LAYOUT_INVALID} the write would, so a combined edit can refuse BEFORE it changes anything.
     */
    public void validate(PostByIdEntity post, LayoutPatch patch, int removedIndex) {
        int before = post.getMediaUrls() == null ? 0 : post.getMediaUrls().size();
        int n = removedIndex >= 0 && removedIndex < before ? before - 1 : before;
        List<PostLayout.ItemLayout> items = patchedItems(post, patch, n, removedIndex);
        PostLayout.Stored stored = PostLayout.parse(post.getLayoutJson());
        String mode = patch.mode() != null ? patch.mode() : stored == null || stored.layout() == null ? null : stored.layout().mode();
        String frame = patch.frameMode() != null ? patch.frameMode() : stored == null || stored.layout() == null ? null : stored.layout().frameMode();
        String arrangement = patch.arrangement() != null ? patch.arrangement()
                : stored == null || stored.layout() == null ? null : stored.layout().arrangement();
        List<String> ids = post.getMediaIds() == null ? null : new ArrayList<>(post.getMediaIds());
        List<String> types = post.getMediaTypes() == null ? null : new ArrayList<>(post.getMediaTypes());
        if (removedIndex >= 0) {
            if (ids != null && removedIndex < ids.size()) ids.remove(removedIndex);
            if (types != null && removedIndex < types.size()) types.remove(removedIndex);
        }
        resolve(ids, types, n, items, mode, frame, arrangement, 1);       // throws on an unknown mode / frame / arrangement
    }

    private List<PostLayout.ItemLayout> patchedItems(PostByIdEntity post, LayoutPatch patch, int n, int removedIndex) {
        if (n == 0) throw new BadRequestException("This post has no photo or video to lay out.", "LAYOUT_INVALID");
        if (patch == null) throw new BadRequestException("Send a layout.", "LAYOUT_INVALID");
        PostLayout.Stored stored = PostLayout.parse(post.getLayoutJson());
        List<PostLayout.ItemLayout> items = new ArrayList<>();
        int before = post.getMediaUrls() == null ? 0 : post.getMediaUrls().size();
        for (int i = 0; i < before && items.size() < n; i++) {
            if (i == removedIndex) continue;
            PostLayout.ItemLayout cur = stored == null ? null : stored.item(i);
            items.add(cur != null ? cur : new PostLayout.ItemLayout("FIT", 0.5, 0.5, null));
        }
        while (items.size() < n) items.add(new PostLayout.ItemLayout("FIT", 0.5, 0.5, null));
        if (patch.items() != null) {
            for (ItemPatch ip : patch.items()) {
                if (ip == null || ip.position() == null || ip.position() < 0 || ip.position() >= n) throw new BadRequestException("This post has no item " + (ip == null ? null : ip.position()) + ".", "LAYOUT_INVALID");
                PostLayout.ItemLayout cur = items.get(ip.position());
                String fit = cur.fitMode();
                if (ip.fitMode() != null) {
                    fit = ip.fitMode().trim().toUpperCase(Locale.ROOT);
                    if (!FITS.contains(fit)) throw new BadRequestException("Unknown fit mode " + ip.fitMode() + ".", "LAYOUT_INVALID");
                }
                Double fx = cur.focalX(), fy = cur.focalY();
                if (ip.focal() != null) {
                    if (bad(ip.focal().x()) || bad(ip.focal().y())) throw new BadRequestException("A focal point is 0 to 1.", "LAYOUT_INVALID");
                    fx = ip.focal().x(); fy = ip.focal().y();
                }
                String alt = ip.altText() != null ? ip.altText() : cur.altText();
                if (alt != null && alt.length() > props.getLimits().getAltTextMax()) throw new BadRequestException("Alt text is too long.", "LAYOUT_INVALID");
                items.set(ip.position(), new PostLayout.ItemLayout(fit, fx, fy, alt));
            }
        }
        return items;
    }

    /** Writes a layout patch. The caller (PostActionsService) has done the ownership, moderation, version and rate-limit checks. */
    public PostResponse edit(UUID userId, UUID postId, LayoutPatch patch) {
        PostByIdEntity post = posts.getById(postId);
        if (post == null || !userId.equals(post.getAuthorId()) || isGone(post)) throw new AppException("Post not found.", HttpStatus.NOT_FOUND, "POST_NOT_FOUND");
        int n = post.getMediaUrls() == null ? 0 : post.getMediaUrls().size();
        List<PostLayout.ItemLayout> items = patchedItems(post, patch, n, -1);
        PostLayout.Stored stored = PostLayout.parse(post.getLayoutJson());
        int version = stored == null || stored.layout() == null ? 1 : stored.layout().version() + 1;
        String mode = patch.mode() != null ? patch.mode() : stored == null || stored.layout() == null ? null : stored.layout().mode();
        String frame = patch.frameMode() != null ? patch.frameMode() : stored == null || stored.layout() == null ? null : stored.layout().frameMode();
        String arrangement = patch.arrangement() != null ? patch.arrangement()
                : stored == null || stored.layout() == null ? null : stored.layout().arrangement();
        resolveAndWrite(post, n, items, mode, frame, arrangement, version);
        return hydrator.hydrate(posts.getById(postId));
    }

    /**
     * A photo was removed from a post (docs/post-actions/): drop its item from the stored layout and resolve the frame again for the
     * photos that are left. A post without a stored layout is left alone (clients then frame it as they always did).
     */
    public void afterMediaRemoved(UUID postId, int removedIndex, int countBefore) {
        PostByIdEntity post = posts.getById(postId);
        if (post == null) return;
        PostLayout.Stored stored = PostLayout.parse(post.getLayoutJson());
        if (stored == null) return;
        int n = post.getMediaUrls() == null ? 0 : post.getMediaUrls().size();
        if (n == 0) return;
        List<PostLayout.ItemLayout> items = new ArrayList<>();
        for (int i = 0; i < countBefore && items.size() < n; i++) {
            if (i == removedIndex) continue;
            PostLayout.ItemLayout cur = stored.item(i);
            items.add(cur != null ? cur : new PostLayout.ItemLayout("FIT", 0.5, 0.5, null));
        }
        while (items.size() < n) items.add(new PostLayout.ItemLayout("FIT", 0.5, 0.5, null));
        int version = stored.layout() == null ? 1 : stored.layout().version() + 1;
        resolveAndWrite(post, n, items, stored.layout() == null ? null : stored.layout().mode(),
                stored.layout() == null ? null : stored.layout().frameMode(), stored.layout() == null ? null : stored.layout().arrangement(), version);
    }

    private void resolveAndWrite(PostByIdEntity post, int n, List<PostLayout.ItemLayout> items, String mode, String frame,
                                 String arrangement, int version) {
        UUID postId = post.getId();
        PostLayoutDto layout = resolve(post.getMediaIds(), post.getMediaTypes(), n, items, mode, frame, arrangement, version);
        store.write(postId, PostLayout.toJson(layout, items));
    }

    private PostLayoutDto resolve(List<String> mediaIds, List<String> mediaTypes, int n, List<PostLayout.ItemLayout> items,
                                  String mode, String frame, String arrangement, int version) {
        // real sizes from the media assets: the server resolves the frame ratio, never the client
        Map<UUID, MediaVariantHydrator.VariantSet> sets = variants.load(MediaVariantHydrator.collect(mediaIds));
        List<LayoutService.Candidate> cands = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            String id = mediaIds != null && i < mediaIds.size() ? mediaIds.get(i) : null;
            var set = id == null ? null : sets.get(MediaVariantHydrator.parseAssetId(id));
            String type = mediaTypes != null && i < mediaTypes.size() ? mediaTypes.get(i) : "IMAGE";
            cands.add(new LayoutService.Candidate(type, set == null || set.width() == null ? 0 : set.width(), set == null || set.height() == null ? 0 : set.height(),
                    set == null ? null : set.durationMs(), items.get(i).fitMode()));
        }
        return layouts.resolve(cands, mode, frame, version, arrangement);
    }


    private static boolean isGone(PostByIdEntity p) {
        String s = p.getStatus() == null ? "" : p.getStatus().toUpperCase(Locale.ROOT);
        return s.equals("REMOVED") || s.equals("DELETED");
    }

    private static boolean bad(Double v) { return v == null || v.isNaN() || v < 0 || v > 1; }
}
