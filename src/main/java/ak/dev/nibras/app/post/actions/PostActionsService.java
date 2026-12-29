package ak.dev.nibras.app.post.actions;

import ak.dev.nibras.app.common.cache.RateLimiter;
import ak.dev.nibras.app.common.exception.BadRequestException;
import ak.dev.nibras.app.common.exception.ResourceNotFoundException;
import ak.dev.nibras.app.common.security.ContentAccessPolicy;
import ak.dev.nibras.app.common.web.Versions;
import ak.dev.nibras.app.create.layout.PostLayoutService;
import ak.dev.nibras.app.create.postsettings.PostSettingsService;
import ak.dev.nibras.app.post.cassandra.entity.PostByIdEntity;
import ak.dev.nibras.app.post.cassandra.service.CassandraPostService;
import ak.dev.nibras.app.post.cassandra.service.CassandraPostService.DeleteOutcome;
import ak.dev.nibras.app.post.cassandra.service.CassandraPostService.EditResult;
import ak.dev.nibras.app.post.cassandra.service.PostHydrator;
import ak.dev.nibras.app.post.dto.PostResponse;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * The use cases of "edit / delete my own post" behind the controllers (docs/post-actions/DESIGN.md): one place that rate-limits,
 * checks, runs and audits them. Ownership is {@link ContentAccessPolicy} (the signed-in user is the only identity ever used; a user
 * id in a body is never read). The row-level work is {@link CassandraPostService}.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class PostActionsService {

    private final CassandraPostService posts;
    private final PostHydrator hydrator;
    private final RateLimiter rateLimiter;
    private final PostLayoutService layouts;
    private final PostSettingsService settings;
    private final ObjectMapper json;

    @Value("${app.post-actions.edits-per-minute:30}")  private int editsPerMinute = 30;
    @Value("${app.post-actions.deletes-per-minute:30}") private int deletesPerMinute = 30;

    // ── edit ──────────────────────────────────────────────────────────────

    /** {@code PATCH /api/v1/posts/{id}}: the answer is the post as it is now (new {@code version}, {@code editedAt}). */
    public PostResponse edit(UUID userId, UUID postId, JsonNode body, String ifMatch) {
        limitEdits(userId);
        Long expected = Versions.parseIfMatch(ifMatch);
        PostByIdEntity post = posts.getById(postId);
        if (post == null || CassandraPostService.DELETED.equals(post.getStatus())) {
            throw new ResourceNotFoundException("Post", "id", postId);
        }
        ContentAccessPolicy.requireEdit(userId, post.getAuthorId());
        ContentAccessPolicy.requireNotLockedByModeration(post.getStatus());
        PostEditPolicy.Parsed req = PostEditPolicy.parse(post, body);
        if (req.isEmpty()) return hydrator.hydrate(post);

        var cmd = req.command().withExpectedVersion(expected);
        PostLayoutService.LayoutPatch layoutPatch = req.layout() == null ? null : layoutPatch(req.layout());
        // the version check covers the whole request: refuse before ANY write when the client's copy is stale
        Versions.requireOrConflict(expected, post.getVersion());
        // Every check that can answer 400 runs BEFORE the first write, so a refused request changes nothing (review M1). The
        // photo to remove is looked up here too, because the layout patch is meant for the post as it will be after the removal.
        int removeIdx = -1;
        if (cmd.removeMediaId() != null) {
            removeIdx = posts.mediaIndexOf(post, cmd.removeMediaId());
            if (removeIdx < 0) throw new BadRequestException("This post has no such photo.", "MEDIA_NOT_FOUND");
        }
        if (layoutPatch != null) layouts.validate(post, layoutPatch, removeIdx);
        Boolean commentsOff = req.commentsOff();
        boolean commentsChange = commentsOff != null && commentsOff != settings.get(postId).commentsOff();

        List<String> fields = new ArrayList<>(req.touched().size());
        EditResult r = rowEditNeeded(cmd) ? posts.applyEdit(postId, userId, cmd) : null;
        PostByIdEntity current = r != null ? r.post() : post;
        if (rowEditNeeded(cmd) && r == null) throw new ResourceNotFoundException("Post", "id", postId);   // deleted in between
        boolean versionBumped = r != null && r.changed();
        if (r != null && r.changed()) fields.addAll(r.fields());

        boolean layoutChange = layoutPatch != null;
        if (!versionBumped && (layoutChange || commentsChange)) {
            // a layout or comments-off change is a change too: a new version, so a stale client gets its 409 and the others hear of it
            PostByIdEntity bumped = posts.bumpVersion(postId, expected);
            if (bumped == null) throw new ResourceNotFoundException("Post", "id", postId);
            current = bumped;
        }
        if (r != null && r.removedMediaIndex() >= 0) {
            layouts.afterMediaRemoved(postId, r.removedMediaIndex(), r.mediaCountBefore());
            fields.add("layout");
        }
        if (layoutChange) {
            layouts.edit(userId, postId, layoutPatch);
            if (!fields.contains("layout")) fields.add("layout");
        }
        if (commentsChange) {
            boolean reel = "REEL".equalsIgnoreCase(current.getPostType());
            settings.apply(postId, current.getAuthorId(), reel, commentsOff, null, null);
            fields.add("commentsOff");
        }
        if (!fields.isEmpty()) {
            PostByIdEntity fresh = posts.getById(postId);
            posts.announceEdit(fresh == null ? current : fresh, userId, fields);
        }
        PostByIdEntity out = posts.getById(postId);
        return hydrator.hydrate(out == null ? current : out);
    }

    // ── the sibling routes: /layout and /settings obey exactly the same guards as PATCH /posts/{id} ──────

    /** {@code PATCH /api/v1/posts/{id}/layout}. */
    public PostResponse editLayout(UUID userId, UUID postId, PostLayoutService.LayoutPatch patch, String ifMatch) {
        limitEdits(userId);
        Long expected = Versions.parseIfMatch(ifMatch);
        PostByIdEntity post = ownedEditable(userId, postId);
        Versions.requireOrConflict(expected, post.getVersion());
        if (patch == null) throw new BadRequestException("Send a layout.", "LAYOUT_INVALID");
        layouts.validate(post, patch, -1);
        if (posts.bumpVersion(postId, expected) == null) throw new ResourceNotFoundException("Post", "id", postId);
        PostResponse out = layouts.edit(userId, postId, patch);
        PostByIdEntity fresh = posts.getById(postId);
        if (fresh != null) posts.announceEdit(fresh, userId, List.of("layout"));
        return out;
    }

    /** {@code PATCH /api/v1/posts/{id}/settings}: only a value that really changes is written, versioned and audited. */
    public PostSettingsService.Settings editSettings(UUID userId, UUID postId, Boolean commentsOff, Boolean hideLikeCount,
                                                     Boolean allowDownload, String ifMatch) {
        limitEdits(userId);
        Long expected = Versions.parseIfMatch(ifMatch);
        PostByIdEntity post = ownedEditable(userId, postId);
        Versions.requireOrConflict(expected, post.getVersion());
        PostSettingsService.Settings now = settings.get(postId);
        List<String> fields = new ArrayList<>(3);
        if (commentsOff != null && commentsOff != now.commentsOff()) fields.add("commentsOff");
        if (hideLikeCount != null && hideLikeCount != now.hideLikeCount()) fields.add("hideLikeCount");
        if (allowDownload != null && allowDownload != now.allowDownload()) fields.add("allowDownload");
        if (fields.isEmpty()) return now;
        PostByIdEntity bumped = posts.bumpVersion(postId, expected);
        if (bumped == null) throw new ResourceNotFoundException("Post", "id", postId);
        boolean reel = "REEL".equalsIgnoreCase(post.getPostType());
        PostSettingsService.Settings out = settings.apply(postId, post.getAuthorId(), reel, commentsOff, hideLikeCount, allowDownload);
        posts.announceEdit(bumped, userId, fields);
        return out;
    }

    /** The author's own live post; anybody else's, a deleted or an unknown one is a plain 404; a post in the moderators' hands is locked. */
    private PostByIdEntity ownedEditable(UUID userId, UUID postId) {
        PostByIdEntity post = posts.getById(postId);
        if (post == null || !userId.equals(post.getAuthorId()) || CassandraPostService.DELETED.equals(post.getStatus())) {
            throw new ResourceNotFoundException("Post", "id", postId);
        }
        ContentAccessPolicy.requireNotLockedByModeration(post.getStatus());
        return post;
    }

    private static boolean rowEditNeeded(CassandraPostService.EditPostCommand c) {
        return c.textContent() != null || c.visibility() != null || c.locationName() != null || c.locationLat() != null
                || c.locationLng() != null || Boolean.TRUE.equals(c.clearLocation()) || c.topicId() != null
                || Boolean.TRUE.equals(c.clearTopic()) || c.removeMediaId() != null || c.coverUrl() != null;
    }

    private PostLayoutService.LayoutPatch layoutPatch(JsonNode node) {
        try {
            return json.treeToValue(node, PostLayoutService.LayoutPatch.class);
        } catch (Exception e) {
            throw new BadRequestException("The layout is not valid.", "LAYOUT_INVALID");
        }
    }

    // ── delete / restore / forever / list ─────────────────────────────────

    /** {@code DELETE /api/v1/posts/{id}} (and the reel delete): 204 for a delete and for a repeat; 404 unknown; 403 not the author. */
    public DeleteOutcome delete(UUID userId, UUID postId) {
        limitDeletes(userId);
        return posts.deletePost(postId, userId);
    }

    /** {@code POST /api/v1/posts/{id}/restore}. */
    public PostResponse restore(UUID userId, UUID postId) {
        limit("post-restore", userId);
        return hydrator.hydrate(posts.restorePost(postId, userId));
    }

    /** {@code DELETE /api/v1/me/posts/deleted/{id}}. */
    public void deleteForever(UUID userId, UUID postId) {
        limit("post-purge", userId);
        posts.deleteForever(postId, userId);
    }

    /** One item of the Recently deleted list: no text, ever. */
    public record DeletedItem(UUID id, String type, String thumbnailUrl, Instant deletedAt, Instant purgeAfter) { }

    public record DeletedPage(List<DeletedItem> items, String nextCursor) { }

    /** {@code GET /api/v1/me/posts/deleted}: the signed-in user's own list (there is no way to name another user). */
    public DeletedPage recentlyDeleted(UUID userId, String cursor, int limit) {
        Instant at = null;
        if (cursor != null && !cursor.isBlank()) {
            try { at = Instant.parse(cursor.strip()); }
            catch (Exception e) { throw new BadRequestException("The cursor is not valid.", "INVALID_CURSOR"); }
        }
        int size = Math.max(1, Math.min(limit <= 0 ? 20 : limit, 50));
        var page = posts.recentlyDeleted(userId, at, size);
        List<DeletedItem> items = new ArrayList<>(page.items().size());
        for (PostByIdEntity p : page.items()) {
            String thumb = p.getThumbnailUrl() != null ? p.getThumbnailUrl()
                    : p.getMediaUrls() == null || p.getMediaUrls().isEmpty() ? null : p.getMediaUrls().get(0);
            items.add(new DeletedItem(p.getId(), p.getPostType(), thumb, p.getDeletedAt(), p.getPurgeAfter()));
        }
        return new DeletedPage(items, page.next() == null ? null : page.next().toString());
    }

    // ── rate limits (per account, per minute) ─────────────────────────────

    private void limitEdits(UUID userId) {
        rateLimiter.check("post-edit", userId, editsPerMinute > 0 ? editsPerMinute : 30, Duration.ofMinutes(1));
    }

    private void limitDeletes(UUID userId) { limit("post-delete", userId); }

    /** Delete, restore and delete-forever each have their own bucket, so an undo is never refused because of earlier deletes. */
    private void limit(String bucket, UUID userId) {
        rateLimiter.check(bucket, userId, deletesPerMinute > 0 ? deletesPerMinute : 30, Duration.ofMinutes(1));
    }
}
