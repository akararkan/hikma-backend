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

    public PostResponse edit(UUID userId, UUID postId, LayoutPatch patch) {
        PostByIdEntity post = posts.getById(postId);
        if (post == null || !userId.equals(post.getAuthorId()) || isGone(post)) throw new AppException("Post not found.", HttpStatus.NOT_FOUND, "POST_NOT_FOUND");
        int n = post.getMediaUrls() == null ? 0 : post.getMediaUrls().size();
        if (n == 0) throw new BadRequestException("This post has no photo or video to lay out.", "LAYOUT_INVALID");
        if (patch == null) throw new BadRequestException("Send a layout.", "LAYOUT_INVALID");

        PostLayout.Stored stored = PostLayout.parse(post.getLayoutJson());
        List<PostLayout.ItemLayout> items = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            PostLayout.ItemLayout cur = stored == null ? null : stored.item(i);
            items.add(cur != null ? cur : new PostLayout.ItemLayout("FIT", 0.5, 0.5, null));
        }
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

        // real sizes from the media assets: the server resolves the frame ratio, never the client
        Map<UUID, MediaVariantHydrator.VariantSet> sets = variants.load(MediaVariantHydrator.collect(post.getMediaIds()));
        List<LayoutService.Candidate> cands = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            String id = post.getMediaIds() != null && i < post.getMediaIds().size() ? post.getMediaIds().get(i) : null;
            var set = id == null ? null : sets.get(MediaVariantHydrator.parseAssetId(id));
            String type = post.getMediaTypes() != null && i < post.getMediaTypes().size() ? post.getMediaTypes().get(i) : "IMAGE";
            cands.add(new LayoutService.Candidate(type, set == null || set.width() == null ? 0 : set.width(), set == null || set.height() == null ? 0 : set.height(),
                    set == null ? null : set.durationMs(), items.get(i).fitMode()));
        }
        int version = stored == null || stored.layout() == null ? 1 : stored.layout().version() + 1;
        String mode = patch.mode() != null ? patch.mode() : stored == null || stored.layout() == null ? null : stored.layout().mode();
        String frame = patch.frameMode() != null ? patch.frameMode() : stored == null || stored.layout() == null ? null : stored.layout().frameMode();
        String arrangement = patch.arrangement() != null ? patch.arrangement()
                : stored == null || stored.layout() == null ? null : stored.layout().arrangement();
        PostLayoutDto layout = layouts.resolve(cands, mode, frame, version, arrangement);
        store.write(postId, PostLayout.toJson(layout, items));
        return hydrator.hydrate(posts.getById(postId));
    }

    private static boolean isGone(PostByIdEntity p) {
        String s = p.getStatus() == null ? "" : p.getStatus().toUpperCase(Locale.ROOT);
        return s.equals("REMOVED") || s.equals("DELETED");
    }

    private static boolean bad(Double v) { return v == null || v.isNaN() || v < 0 || v > 1; }
}
