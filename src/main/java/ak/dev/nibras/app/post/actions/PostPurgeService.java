package ak.dev.nibras.app.post.actions;

import ak.dev.nibras.app.media.service.MediaIngestService;
import ak.dev.nibras.app.post.cassandra.entity.CommentByPostEntity;
import ak.dev.nibras.app.post.cassandra.entity.PostByIdEntity;
import ak.dev.nibras.app.post.cassandra.entity.SaveLookupEntity;
import ak.dev.nibras.app.post.cassandra.repository.*;
import ak.dev.nibras.app.settings.safety.enums.ReportTargetType;
import ak.dev.nibras.app.settings.safety.repository.ReportRepository;
import ak.dev.nibras.app.user.repository.NotificationRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * The destructive half of a delete (docs/post-actions/). A delete only HIDES a post; this removes it for good: comments, replies,
 * reactions, saves, views, shares, counters and the stored files. It runs
 * <ul>
 *   <li>from the daily {@link PostPurgeJob} once a post's 30 days are over,</li>
 *   <li>at once for "Delete forever" ({@link #deleteForever}),</li>
 *   <li>at once for a cancelled upload (publish-job cancel keeps its hard purge).</li>
 * </ul>
 *
 * <p>Order matters: the child rows go first, then the post row is emptied (its words and file lists), and only then are the files
 * removed, so a failure while removing files can never leave a readable post behind. The file references are written to the queue
 * row BEFORE the post row is emptied, so a failed or interrupted file delete is retried by the next job run from the queue alone.
 * Every step is idempotent. Logs carry counts and ids only.</p>
 *
 * <p>Reported posts (decision D7): "Delete forever" while a report is open hides the post from its owner at once but keeps the row,
 * its comments and its files flagged {@code moderator_hold} until the report closes or 30 days pass.</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class PostPurgeService {

    public static final String DELETED = "DELETED";
    /** How long a hidden copy may outlive "Delete forever", and how long an open report may postpone the natural purge. */
    public static final Duration HOLD = Duration.ofDays(30);

    public enum Result { PURGED, FILES_PENDING, DEFERRED, GONE }

    private final PostByIdRepository postByIdRepo;
    private final CommentByPostRepository commentByPostRepo;
    private final CommentReactionRepository commentReactionRepo;
    private final CommentCounterRepository commentCounterRepo;
    private final ReplyByCommentRepository replyByCommentRepo;
    private final ReactionByPostRepository reactionByPostRepo;
    private final SaveLookupRepository saveLookupRepo;
    private final SaveByUserRepository saveByUserRepo;
    private final ViewByPostRepository viewByPostRepo;
    private final ShareByPostRepository shareByPostRepo;
    private final MediaByPostRepository mediaByPostRepo;
    private final PostCounterRepository postCounterRepo;
    private final DeletedPostByAuthorRepository deletedIndex;
    private final NotificationRepository notificationRepo;
    private final MediaIngestService mediaIngest;
    private final PostPurgeQueue queue;
    private final PostLwt lwt;
    private final MediaPurger mediaPurger;
    private final PostActionAudit audit;
    private final ReportRepository reports;
    private final ThreadPoolTaskExecutor taskExecutor;
    private final NamedParameterJdbcTemplate jdbc;
    private final ObjectProvider<ak.dev.nibras.app.feed.reels.viewer.ReelMetaStore> reelMeta;

    @Autowired(required = false) private ak.dev.nibras.app.create.postsettings.PostSettingsService postSettings;
    /** Custom cover files (Liquibase 049); absent in tests that do not need them. */
    @Autowired(required = false) private PostCoverRefs coverRefs;
    @Autowired(required = false) private ak.dev.nibras.app.guest.events.GuestVisibilityChangedPublisher guestPurge;

    // ── "is a report still open?" (moderator hold) ────────────────────────

    public boolean hasOpenReport(UUID postId) {
        try {
            return reports.hasOpenReport(ReportTargetType.POST, postId);
        } catch (Exception e) {
            // cannot tell: keep the post (the safe side for evidence) rather than destroy it
            log.warn("[POST-PURGE] could not check the reports of {} ({}); keeping it", postId, e.getClass().getSimpleName());
            return true;
        }
    }

    // ── purge ─────────────────────────────────────────────────────────────

    /** Purge in the background (publish-job cancel, "Delete forever"). */
    public void purgeAsync(UUID postId, boolean onlyIfDeleted) {
        taskExecutor.execute(() -> {
            try { purge(postId, onlyIfDeleted); }
            catch (Exception e) { log.warn("[POST-PURGE] background purge of {} failed ({}); the daily job retries", postId, e.getClass().getSimpleName()); }
        });
    }

    /**
     * Claims a soft-deleted post for destruction, in one lightweight transaction ({@code IF version = ? AND status = 'DELETED'}) that
     * also clears {@code status_before_delete}: from this instant a restore answers 404 (its own transaction needs the same version and a
     * non-null {@code status_before_delete}), so a purge and a restore can never both win (review H2, live bug 1).
     *
     * @param dueBy when set (the daily job), a post whose {@code purge_after} is later than this (it was restored and deleted again) is left alone
     * @return the claimed row, or null when there is nothing to purge (unknown, restored, taken over by moderators, not due yet)
     */
    PostByIdEntity claim(UUID postId, Instant dueBy) {
        for (int attempt = 0; attempt < 5; attempt++) {
            PostByIdEntity c = postByIdRepo.findById(postId).orElse(null);
            if (c == null) { queue.done(postId); return null; }
            if (!DELETED.equals(c.getStatus())) { queue.cancel(postId); return null; }
            if (dueBy != null && c.getPurgeAfter() != null && c.getPurgeAfter().isAfter(dueBy)
                    && !Boolean.TRUE.equals(c.getModeratorHold()) && c.getStatusBeforeDelete() != null) {
                return null;                                              // deleted again later: the queue row of the new delete is the one that counts
            }
            Instant now = Instant.now();
            java.util.Map<String, Object> set = new java.util.LinkedHashMap<>();
            set.put("status_before_delete", null);
            set.put("updated_at", now);
            set.put("version", (c.getVersion() == null ? 0L : c.getVersion()) + 1);
            if (lwt.update(postId, c.getVersion(), DELETED, set)) {
                PostLwt.applyTo(c, set);
                return c;
            }
        }
        throw new IllegalStateException("purge claim kept losing");        // the job counts it as failed and the next run tries again
    }

    /**
     * Removes everything of a post. {@code onlyIfDeleted}: the daily job and "Delete forever" never touch a post that is not
     * soft-deleted (a restored post, or one moderators took over, just leaves the queue). The post is CLAIMED first ({@link #claim}).
     */
    public Result purge(UUID postId, boolean onlyIfDeleted) {
        return purge(postId, onlyIfDeleted, null);
    }

    public Result purge(UUID postId, boolean onlyIfDeleted, Instant dueBy) {
        PostByIdEntity c = claim(postId, dueBy);
        if (c == null) return Result.GONE;

        List<String> refs = mediaRefs(c);
        refs.addAll(coverFileRefs(c));
        cascade(postId);
        if (refs.isEmpty()) {
            // nothing to remove from storage; a FILES_PENDING row of an earlier run (rows already scrubbed) must survive
            queue.doneUnlessFilesPending(postId);
        } else {
            queue.markFilesPending(postId, c.getAuthorId(), refs);      // BEFORE the row is emptied: the list must survive a crash
        }
        if (!lwt.scrub(postId, Instant.now())) {
            // somebody (a moderator takedown) took the row over after our claim: leave what is left of it alone
            log.warn("[POST-PURGE] {} was no longer deleted when its row was to be emptied; left as it is", postId);
        }
        if (coverRefs != null) coverRefs.clear(postId);
        if (c.getAuthorId() != null && c.getDeletedAt() != null) {
            try { deletedIndex.deleteRow(c.getAuthorId(), c.getDeletedAt(), postId); }
            catch (Exception e) { log.warn("[POST-PURGE] recently-deleted row of {} not removed ({})", postId, e.getClass().getSimpleName()); }
        }
        ak.dev.nibras.app.guest.events.GuestPurge.post(guestPurge, postId);
        audit.record(postId, null, PostActionAudit.PURGE, List.of());
        log.info("[POST-PURGE] rows of {} purged ({} stored file reference(s))", postId, refs.size());
        return refs.isEmpty() ? Result.PURGED : removeFiles(postId, refs);
    }

    /**
     * A custom cover (a separate asset chosen with {@code coverUrl}) goes with the post, unless it is one of the post's own photos or
     * another post uses it as well. Read BEFORE the row is emptied, like every other file reference.
     */
    private List<String> coverFileRefs(PostByIdEntity c) {
        List<String> out = new ArrayList<>();
        if (coverRefs == null) return out;
        List<String> own = c.getMediaIds() == null ? List.of() : c.getMediaIds();
        for (UUID asset : coverRefs.of(c.getId())) {
            if (own.contains(asset.toString()) || !coverRefs.exclusiveTo(c.getId(), asset)) continue;
            out.add("a:" + asset);
        }
        return out;
    }

    /** The job's retry of files that could not be removed last time. */
    public Result retryFiles(PostPurgeQueue.Entry entry) {
        if (entry.mediaRefs() == null || entry.mediaRefs().isEmpty()) { queue.done(entry.postId()); return Result.PURGED; }
        return removeFiles(entry.postId(), entry.mediaRefs());
    }

    private Result removeFiles(UUID postId, List<String> refs) {
        List<String> removed = new ArrayList<>();
        List<String> failed = new ArrayList<>();
        for (String ref : refs) {
            try {
                if (ref.startsWith("a:")) mediaIngest.deleteAsset(UUID.fromString(ref.substring(2)));
                else if (ref.startsWith("k:")) mediaIngest.deleteByStorageKey(ref.substring(2));
                removed.add(ref);
            } catch (Exception e) {
                failed.add(ref);
                log.warn("[POST-PURGE] a stored file of {} could not be removed ({}); it is retried", postId, e.getClass().getSimpleName());
            }
        }
        try {
            if (!removed.isEmpty()) mediaPurger.purge(removed);
        } catch (Exception e) {
            // the CDN could not be told: keep the whole list so the next run asks again (the storage delete is dedup-safe to repeat)
            log.warn("[POST-PURGE] the CDN purge of {} failed ({}); retrying later", postId, e.getClass().getSimpleName());
            queue.filesRemaining(postId, refs);
            return Result.FILES_PENDING;
        }
        if (failed.isEmpty()) {
            queue.done(postId);
            return Result.PURGED;
        }
        queue.filesRemaining(postId, failed);
        return Result.FILES_PENDING;
    }

    // ── delete forever ────────────────────────────────────────────────────

    /**
     * "Delete forever". Before this returns the post is CLAIMED (see {@link #claim}), so a restore sent a moment later is 404, not a
     * resurrection (live bug 1). With no open report the rows and files are then purged in the background (the queue row makes the daily
     * job finish it if that fails). With an open report a hidden copy stays for the moderators ({@code moderator_hold}, written in a
     * lightweight transaction; restore refuses a held post).
     *
     * @return true when the copy was kept for moderators
     * @throws ak.dev.nibras.app.common.exception.ResourceNotFoundException the post is no longer in Recently deleted (restored meanwhile)
     */
    public boolean deleteForever(PostByIdEntity c, Instant now) {
        UUID postId = c.getId();
        if (hasOpenReport(postId)) {
            PostByIdEntity cur = c;
            boolean held = false;
            for (int attempt = 0; attempt < 4 && !held; attempt++) {
                java.util.Map<String, Object> hold = new java.util.LinkedHashMap<>();
                hold.put("moderator_hold", Boolean.TRUE);
                hold.put("updated_at", now);
                held = lwt.update(postId, cur.getVersion(), DELETED, withVersion(hold, cur.getVersion()));
                if (!held) {
                    cur = postByIdRepo.findById(postId).orElse(null);
                    if (cur == null || !DELETED.equals(cur.getStatus())) {
                        throw new ak.dev.nibras.app.common.exception.ResourceNotFoundException("Post", "id", postId);
                    }
                }
            }
            if (!held) throw new IllegalStateException("hold kept losing");
            removeFromTrash(cur);
            queue.hold(postId, c.getAuthorId(), now.plus(HOLD));
            audit.record(postId, c.getAuthorId(), PostActionAudit.PURGE, List.of("moderatorHold"));
            log.info("[POST-PURGE] {} kept hidden for the moderators until its report closes or 30 days pass", postId);
            return true;
        }
        queue.schedule(postId, c.getAuthorId(), now);                // before the claim: if the background run fails, the daily job sees it as due
        PostByIdEntity claimed = claim(postId, null);
        if (claimed == null) throw new ak.dev.nibras.app.common.exception.ResourceNotFoundException("Post", "id", postId);
        removeFromTrash(claimed.getDeletedAt() == null ? c : claimed);
        audit.record(postId, c.getAuthorId(), PostActionAudit.PURGE, List.of("deleteForever"));
        purgeAsync(postId, true);
        return false;
    }

    private void removeFromTrash(PostByIdEntity c) {
        if (c.getAuthorId() != null && c.getDeletedAt() != null) {
            try { deletedIndex.deleteRow(c.getAuthorId(), c.getDeletedAt(), c.getId()); }
            catch (Exception e) { log.warn("[POST-PURGE] recently-deleted row of {} not removed ({})", c.getId(), e.getClass().getSimpleName()); }
        }
    }

    private static java.util.Map<String, Object> withVersion(java.util.Map<String, Object> set, Long current) {
        set.put("version", (current == null ? 0L : current) + 1);
        return set;
    }

    // ── internals ─────────────────────────────────────────────────────────

    /** {@code a:<assetId>} for pipeline assets, {@code k:<key>} for legacy objects; the poster of a legacy post rides along. */
    static List<String> mediaRefs(PostByIdEntity c) {
        List<String> out = new ArrayList<>();
        List<String> urls = c.getMediaUrls();
        List<String> ids = c.getMediaIds();
        if (urls != null) {
            for (int i = 0; i < urls.size(); i++) {
                String rawId = ids != null && i < ids.size() ? ids.get(i) : null;
                if (rawId != null && !rawId.isBlank()) {
                    try {
                        out.add("a:" + UUID.fromString(rawId));
                        continue;
                    } catch (IllegalArgumentException ignored) {
                        // fall through to the key derived from the URL
                    }
                }
                String key = keyFromProxyUrl(urls.get(i));
                if (key != null) out.add("k:" + key);
            }
        }
        if ((ids == null || ids.isEmpty()) && c.getThumbnailUrl() != null) {
            String key = keyFromProxyUrl(c.getThumbnailUrl());
            if (key != null) out.add("k:" + key);
        }
        return out;
    }

    /** {@code …/api/v1/media/{key}} to {@code key}; null for foreign URLs. */
    private static String keyFromProxyUrl(String url) {
        if (url == null) return null;
        int idx = url.indexOf("/api/v1/media/");
        return idx < 0 ? null : url.substring(idx + "/api/v1/media/".length());
    }

    /** Best-effort per step: one misbehaving table must not strand the rest. */
    private void cascade(UUID postId) {
        try {
            List<CommentByPostEntity> comments = commentByPostRepo.findAllForPost(postId);
            for (CommentByPostEntity c : comments) {
                UUID commentId = c.getCommentId();
                if (commentId == null) continue;
                step(() -> commentReactionRepo.deleteAllForComment(commentId), "comment reactions", postId);
                step(() -> replyByCommentRepo.deleteAllUnder(commentId), "replies", postId);
                step(() -> commentCounterRepo.deleteByCommentId(commentId), "comment counters", postId);
            }
        } catch (Exception e) {
            log.warn("[POST-PURGE] comment scan of {} failed ({})", postId, e.getClass().getSimpleName());
        }
        step(() -> commentByPostRepo.deleteAllForPost(postId), "comments", postId);
        try {
            for (SaveLookupEntity s : saveLookupRepo.findAllByPostId(postId)) {
                if (s.getUserId() == null || s.getCreatedAt() == null) continue;
                step(() -> saveByUserRepo.delete(s.getUserId(), s.getCreatedAt(), postId), "saves_by_user", postId);
            }
        } catch (Exception e) {
            log.warn("[POST-PURGE] save scan of {} failed ({})", postId, e.getClass().getSimpleName());
        }
        step(() -> saveLookupRepo.deleteAllForPost(postId), "saves", postId);
        step(() -> reactionByPostRepo.deleteAllForPost(postId), "reactions", postId);
        step(() -> viewByPostRepo.deleteAllForPost(postId), "views", postId);
        step(() -> shareByPostRepo.deleteAllForPost(postId), "shares", postId);
        step(() -> mediaByPostRepo.deleteAllFor(postId), "album rows", postId);
        step(() -> postCounterRepo.deleteByPostId(postId), "counters", postId);
        step(() -> notificationRepo.deleteAllByResourceId(postId), "legacy notifications", postId);
        if (postSettings != null) step(() -> postSettings.delete(postId), "post settings", postId);
        // reels: the viewer's own tables go with the reel (kept until now so a restore loses nothing)
        step(() -> jdbc.update("DELETE FROM reel_translations WHERE reel_id = :r", new MapSqlParameterSource("r", postId)), "reel translations", postId);
        step(() -> reelMeta.ifAvailable(m -> m.delete(postId)), "reel meta", postId);
    }

    private void step(Runnable r, String what, UUID postId) {
        try { r.run(); }
        catch (Exception e) { log.warn("[POST-PURGE] {} of {} not removed ({})", what, postId, e.getClass().getSimpleName()); }
    }
}
