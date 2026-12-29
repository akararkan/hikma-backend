package ak.dev.nibras.app.moderation.workflow;

import ak.dev.nibras.app.common.tag.service.ContentTagService;
import ak.dev.nibras.app.moderation.enums.ModeratedEntityType;
import ak.dev.nibras.app.moderation.enums.ModerationStatus;
import ak.dev.nibras.app.moderation.repository.ModerationCaseRepository;
import ak.dev.nibras.app.moderation.safety.MediaHoldService;
import ak.dev.nibras.app.post.cassandra.entity.PostByIdEntity;
import ak.dev.nibras.app.post.cassandra.repository.PostByIdRepository;
import ak.dev.nibras.app.post.cassandra.service.CassandraPostService;
import ak.dev.nibras.app.post.search.service.PostSearchService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * "A post with any non-approved media is not public, not indexed and not notified until all of its media is approved."
 *
 * <p>Posts already have a hidden state — {@code PENDING_REVIEW} — that the feed hydrators, the single-post 404 gate and
 * the search layer honour, and a single publication path ({@code CassandraPostService.publishSideEffects}: follower
 * fan-out, search index, tags, mentions). This gate reuses both: in ENFORCE a post created with unapproved media is
 * written {@code PENDING_REVIEW}, its publication is deferred, and one {@code moderation_post_waits} row per asset records
 * what it is waiting for. When the LAST wait clears (and text moderation does not hold the post either) it publishes
 * through that same path; if an asset is rejected the post is rejected.</p>
 *
 * <p><b>Edits.</b> An edit that adds or swaps media goes through the same gate ({@link #replaceWaits}): the post is
 * hidden again while any of its CURRENT media is unapproved. Because the post was already published once, its release
 * re-runs only the edit-side effects (search + tags), never the full publish fan-out that would duplicate every
 * follower's feed row and notification — that is what the {@code edit} flag on the wait row records. Removing the
 * unapproved media in a later edit clears the wait.</p>
 */
@Slf4j
@Service
public class PostPublicationGate {

    /** Guest mode: tells the CDN and the guest projection that this changed (fire-and-forget, never throws). */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private ak.dev.nibras.app.guest.events.GuestVisibilityChangedPublisher guestPurge;


    private final WorkflowProperties props;
    private final MediaHoldService holds;
    private final NamedParameterJdbcTemplate jdbc;
    private final ObjectProvider<CassandraPostService> postService;
    private final PostByIdRepository posts;
    private final ModerationCaseRepository cases;
    private final PostSearchService search;
    private final ContentTagService tags;

    public PostPublicationGate(WorkflowProperties props, MediaHoldService holds, NamedParameterJdbcTemplate jdbc,
                               ObjectProvider<CassandraPostService> postService, PostByIdRepository posts,
                               ModerationCaseRepository cases, PostSearchService search, ContentTagService tags) {
        this.props = props; this.holds = holds; this.jdbc = jdbc; this.postService = postService;
        this.posts = posts; this.cases = cases; this.search = search; this.tags = tags;
    }

    /** The assets among {@code rawMediaIds} that must not be public yet. Empty unless the workflow is ENFORCING. */
    public List<UUID> unapproved(List<String> rawMediaIds) {
        List<UUID> out = new ArrayList<>();
        if (!props.getMode().enforcing() || rawMediaIds == null) return out;
        for (String raw : rawMediaIds) {
            UUID id = parse(raw);
            if (id != null && holds.isAssetBlocked(id)) out.add(id);
        }
        return out;
    }

    /** Same as {@link #unapproved}, for the URL lists a post stores ({@code mediaUrls}). Order-preserving, de-duplicated. */
    public List<UUID> unapprovedUrls(List<String> urls) {
        List<UUID> out = new ArrayList<>();
        if (!props.getMode().enforcing() || urls == null) return out;
        for (String u : urls) {
            UUID id = MediaHoldService.assetOfUrl(u).orElse(null);
            if (id != null && !out.contains(id) && holds.isAssetBlocked(id)) out.add(id);
        }
        return out;
    }

    /** Records what the (hidden) post waits for, then re-checks: an asset approved in the meantime must not strand the post. */
    public void registerWaits(UUID postId, List<UUID> assetIds) {
        registerWaits(postId, assetIds, false);
    }

    /** @param edit true when the post had ALREADY been published (release must not re-run the publish fan-out) */
    public void registerWaits(UUID postId, List<UUID> assetIds, boolean edit) {
        if (assetIds == null || assetIds.isEmpty()) return;
        for (UUID a : assetIds) {
            jdbc.update("INSERT INTO moderation_post_waits (post_id, asset_id, edit) VALUES (:p, :a, :e) ON CONFLICT DO NOTHING",
                    Map.of("p", postId, "a", a, "e", edit));
        }
        reconcilePost(postId);
    }

    /**
     * An EDIT changed the post's media: its waits become exactly the unapproved assets among the new media.
     * {@code wasPublished} is the post's status BEFORE the edit; the flag survives from earlier edit-holds so a second
     * edit cannot turn an edit-release into a first publish.
     */
    public void replaceWaits(UUID postId, List<UUID> assetIds, boolean wasPublished) {
        Boolean prior = jdbc.queryForObject("SELECT COALESCE(bool_or(edit), false) FROM moderation_post_waits WHERE post_id = :p", Map.of("p", postId), Boolean.class);
        boolean edit = wasPublished || Boolean.TRUE.equals(prior);
        jdbc.update("DELETE FROM moderation_post_waits WHERE post_id = :p", Map.of("p", postId));
        if (assetIds == null || assetIds.isEmpty()) {
            publishIfClear(postId, edit);          // the unapproved media was edited out: nothing left to wait for
            return;
        }
        registerWaits(postId, assetIds, edit);
    }

    public boolean hasWaits(UUID postId) {
        Integer n = jdbc.queryForObject("SELECT count(*) FROM moderation_post_waits WHERE post_id = :p", Map.of("p", postId), Integer.class);
        return n != null && n > 0;
    }

    /** An asset was approved: release the posts that waited for it. */
    public void onAssetApproved(UUID assetId) {
        for (UUID post : postsWaitingOn(assetId)) {
            try { reconcilePost(post); } catch (Exception e) { log.warn("[MOD-WF] could not release post {} after asset {} approval: {}", post, assetId, e.getMessage()); }
        }
    }

    /** An asset was rejected: the posts that waited for it are rejected too (hidden, de-indexed). */
    public void onAssetRejected(UUID assetId) {
        for (UUID post : postsWaitingOn(assetId)) {
            try {
                PostByIdEntity p = posts.findById(post).orElse(null);
                if (p != null && !"REJECTED".equalsIgnoreCase(p.getStatus())) {
                    p.setStatus("REJECTED");
                    p.setUpdatedAt(Instant.now());
                    posts.save(p);
                    ak.dev.nibras.app.guest.events.GuestPurge.post(guestPurge, post);
                    search.deleteAsync(post);
                    try { tags.untag(post); } catch (Exception ex) { log.debug("[MOD-WF] untag failed for {}: {}", post, ex.getMessage()); }
                    log.info("[MOD-WF] post {} rejected because media {} was rejected", post, assetId);
                }
                jdbc.update("DELETE FROM moderation_post_waits WHERE post_id = :p", Map.of("p", post));
            } catch (Exception e) {
                log.warn("[MOD-WF] could not reject post {} after asset {} rejection: {}", post, assetId, e.getMessage());
            }
        }
    }

    /** Drops waits whose asset is now public; publishes the post when none remain. Idempotent. */
    public void reconcilePost(UUID postId) {
        List<UUID> assets = jdbc.query("SELECT asset_id FROM moderation_post_waits WHERE post_id = :p", Map.of("p", postId), (rs, i) -> rs.getObject(1, UUID.class));
        boolean edit = Boolean.TRUE.equals(jdbc.queryForObject("SELECT COALESCE(bool_or(edit), false) FROM moderation_post_waits WHERE post_id = :p", Map.of("p", postId), Boolean.class));
        for (UUID a : assets) {
            if (!holds.isAssetBlocked(a)) jdbc.update("DELETE FROM moderation_post_waits WHERE post_id = :p AND asset_id = :a", Map.of("p", postId, "a", a));
        }
        if (hasWaits(postId)) return;
        publishIfClear(postId, edit);
    }

    /** Publishes a PENDING_REVIEW post whose media is clear, unless text moderation still holds it. */
    private void publishIfClear(UUID postId, boolean edit) {
        PostByIdEntity post = posts.findById(postId).orElse(null);
        if (post == null || !"PENDING_REVIEW".equalsIgnoreCase(post.getStatus())) return;
        boolean textHeld = cases.findFirstByEntityTypeAndEntityRefOrderByRevisionDesc(ModeratedEntityType.POST, postId.toString())
                .map(c -> c.getStatus() == ModerationStatus.PENDING || c.getStatus() == ModerationStatus.IN_REVIEW).orElse(false);
        if (textHeld) return;                    // PostModerationApplier.onApproved will publish once the text clears
        post.setStatus("PUBLISHED");
        post.setUpdatedAt(Instant.now());
        posts.save(post);
        String cover = post.getMediaUrls() == null || post.getMediaUrls().isEmpty() ? null : post.getMediaUrls().get(0);
        String text = post.getTextContent();
        if (edit) {
            // Already published once: followers hold their feed rows. Only the stores with their own copy are stale.
            postService.getObject().republishEditedText(post, cover);
            log.info("[MOD-WF] post {} re-published after an edit: all of its media is approved", postId);
        } else {
            postService.getObject().publishSideEffects(post, text == null ? null : text.length() > 280 ? text.substring(0, 280) : text, cover);
            log.info("[MOD-WF] post {} published: all of its media is approved", postId);
        }
    }

    /** Sweeper safety net: waits whose asset was decided while no event was delivered. */
    public int reconcileAll(int limit) {
        List<UUID> postIds = jdbc.query("SELECT DISTINCT post_id FROM moderation_post_waits ORDER BY post_id LIMIT :l", Map.of("l", limit), (rs, i) -> rs.getObject(1, UUID.class));
        int n = 0;
        for (UUID p : postIds) {
            try { reconcilePost(p); n++; } catch (Exception e) { log.debug("[MOD-WF] reconcile of post {} failed: {}", p, e.getMessage()); }
        }
        return n;
    }

    private List<UUID> postsWaitingOn(UUID assetId) {
        return jdbc.query("SELECT post_id FROM moderation_post_waits WHERE asset_id = :a", Map.of("a", assetId), (rs, i) -> rs.getObject(1, UUID.class));
    }

    private static UUID parse(String raw) {
        if (raw == null || raw.isBlank()) return null;
        try { return UUID.fromString(raw.trim()); } catch (IllegalArgumentException e) { return null; }
    }

    /** Test helper. */
    Set<UUID> waitsOf(UUID postId) {
        return Set.copyOf(jdbc.query("SELECT asset_id FROM moderation_post_waits WHERE post_id = :p", Map.of("p", postId), (rs, i) -> rs.getObject(1, UUID.class)));
    }
}
