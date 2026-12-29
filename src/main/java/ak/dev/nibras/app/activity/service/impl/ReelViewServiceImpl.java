package ak.dev.nibras.app.activity.service.impl;

import ak.dev.nibras.app.activity.cassandra.entity.ReelViewEntity;
import ak.dev.nibras.app.activity.cassandra.repository.ReelViewCassandraRepository;
import ak.dev.nibras.app.activity.dto.ReelViewResponse;
import ak.dev.nibras.app.activity.mapper.ReelViewMapper;
import ak.dev.nibras.app.activity.service.ReelViewService;
import ak.dev.nibras.app.activity.service.UserActivityService;
import ak.dev.nibras.app.post.cassandra.service.CassandraViewService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.List;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;

/**
 * Reel-watch history — Cassandra-backed.
 *
 * Per-watch rows live in {@code reel_views_by_user}; the underlying post's
 * unique-viewer counter still bumps through {@link CassandraViewService},
 * which is idempotent via Redis NX dedupe.
 *
 * The {@link ReelViewService} contract is unchanged.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ReelViewServiceImpl implements ReelViewService {

    /** Watch-signal thresholds: ≤3 s is a swipe-away (negative signal),
     *  ≥10 s is an engaged watch (positive). Between them is a plain view,
     *  already counted by the dedupe'd view bump. */
    private static final int QUICK_SKIP_SECONDS = 3;
    private static final int ENGAGED_SECONDS    = 10;

    private final ReelViewCassandraRepository reelRepo;
    private final ReelViewMapper              mapper;
    private final UserActivityService         userActivityService;
    private final CassandraViewService        viewService;
    private final ak.dev.nibras.app.post.cassandra.service.AuthorAffinityService affinityService;

    /*
     * Your Activity v2 (docs/activity/ACTIVITY_API.md). Optional (setters) so the constructor shape stays; absent in
     * slim contexts, where nothing is paused and nothing is teed.
     */
    private ak.dev.nibras.app.activity.v2.ActivitySettingsService historySettings;
    private ak.dev.nibras.app.activity.v2.ActivityViewRecorder    viewRecorder;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setHistorySettings(ak.dev.nibras.app.activity.v2.ActivitySettingsService historySettings) {
        this.historySettings = historySettings;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setViewRecorder(ak.dev.nibras.app.activity.v2.ActivityViewRecorder viewRecorder) {
        this.viewRecorder = viewRecorder;
    }

    /* Reel summaries for the history list. Optional for the same reason; absent = rows carry only the reel id. */
    private ak.dev.nibras.app.activity.v2.ActivityContentResolver contentResolver;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setContentResolver(ak.dev.nibras.app.activity.v2.ActivityContentResolver contentResolver) {
        this.contentResolver = contentResolver;
    }

    @Override
    public ReelViewResponse recordWatch(UUID userId, UUID postId, Integer watchedSeconds) {
        // History paused: no watch-history row anywhere (this table, the activity log, the v2 view table). The
        // public view counter and the affinity signal below still run: they are not the user's history.
        boolean paused = historySettings != null && historySettings.isHistoryPaused(userId);
        ReelViewEntity row = ReelViewEntity.builder()
                .userId(userId).createdAt(Instant.now())
                .reelViewId(UUID.randomUUID())
                .postId(postId).watchedSeconds(watchedSeconds)
                .build();
        if (!paused) reelRepo.save(row);

        // Bump the post's unique-viewer counter (idempotent per (post,user)
        // within the dedupe window), then log the watch in activity history.
        viewService.recordView(postId, userId);
        userActivityService.recordReelWatch(userId, postId, watchedSeconds);   // pause-gated inside the log's write
        // Tee into the de-duplicated v2 watch history (skips the viewer's own reel; best-effort).
        if (!paused && viewRecorder != null) viewRecorder.recordReelWatch(userId, postId, watchedSeconds);

        // Watch-quality signal into the interest graph — the strongest
        // implicit signal short-form feeds train on. Best-effort: affinity
        // writes never fail the watch itself. Progress pings from one
        // session can repeat; the counter tolerates that noise.
        if (watchedSeconds != null) {
            if (watchedSeconds <= QUICK_SKIP_SECONDS) {
                affinityService.recordForPost(userId, postId,
                        ak.dev.nibras.app.post.cassandra.service.AuthorAffinityService.WEIGHT_QUICK_SKIP);
            } else if (watchedSeconds >= ENGAGED_SECONDS) {
                affinityService.recordForPost(userId, postId,
                        ak.dev.nibras.app.post.cassandra.service.AuthorAffinityService.WEIGHT_WATCH);
            }
        }

        return mapper.toResponse(row);
    }

    @Override
    public void recordPostView(UUID postId, UUID viewerId) {
        viewService.recordView(postId, viewerId);
    }

    @Override
    public Page<ReelViewResponse> listMyWatched(UUID userId, Pageable pageable) {
        List<ReelViewResponse> content = withSummaries(userId, reelRepo.firstPage(userId, pageable.getPageSize()));
        return new PageImpl<>(content, pageable, content.size());
    }

    static final int MAX_PAGE = 50;
    /** Upper bound when the caller gives none: Cassandra needs a value, and no watch is stamped in the future. */
    private static final java.time.Duration AHEAD = java.time.Duration.ofDays(1);

    @Override
    public ReelViewResponse.CursorPage pageMyWatched(UUID userId, Instant since, Instant until, String cursor, int limit) {
        int size = Math.max(1, Math.min(limit, MAX_PAGE));
        Instant from = since == null ? Instant.EPOCH : since;
        Instant before = until == null ? Instant.now().plus(AHEAD) : until;
        Instant after = decodeCursor(cursor);
        if (after != null && after.isBefore(before)) before = after;
        if (!from.isBefore(before)) return new ReelViewResponse.CursorPage(List.of(), null);

        List<ReelViewEntity> rows = reelRepo.range(userId, from, before, size + 1);
        boolean more = rows.size() > size;
        if (more) rows = rows.subList(0, size);
        // created_at is the clustering key; the next page starts strictly below the last row shown.
        String next = more ? String.valueOf(rows.get(rows.size() - 1).getCreatedAt().toEpochMilli()) : null;
        return new ReelViewResponse.CursorPage(withSummaries(userId, rows), next);
    }

    static Instant decodeCursor(String cursor) {
        if (cursor == null || cursor.isBlank()) return null;
        try {
            return Instant.ofEpochMilli(Long.parseLong(cursor.strip()));
        } catch (RuntimeException e) {
            throw new ak.dev.nibras.app.common.exception.AppException("cursor is not valid.",
                    org.springframework.http.HttpStatus.BAD_REQUEST, "INVALID_PARAM");
        }
    }

    /** Rows with the reel's summary where the viewer may still see it; a failed lookup leaves ids only (fail closed). */
    private List<ReelViewResponse> withSummaries(UUID userId, List<ReelViewEntity> rows) {
        java.util.Map<UUID, ReelViewResponse.ReelSummary> summaries = java.util.Map.of();
        if (contentResolver != null && !rows.isEmpty()) {
            try {
                summaries = contentResolver.reelSummaries(userId, rows.stream().map(ReelViewEntity::getPostId).toList());
            } catch (RuntimeException e) {
                log.warn("[REEL] watch-history summaries failed for {} rows: {}", rows.size(), e.getClass().getSimpleName());
            }
        }
        final java.util.Map<UUID, ReelViewResponse.ReelSummary> found = summaries;
        return rows.stream().map(r -> mapper.toResponse(r, r.getPostId() == null ? null : found.get(r.getPostId()))).toList();
    }

    @Override
    public Set<UUID> recentlyWatchedPostIds(UUID userId, int limit) {
        Set<UUID> ids = new HashSet<>();
        for (ReelViewEntity row : reelRepo.firstPage(userId, Math.max(1, limit))) {
            if (row.getPostId() != null) ids.add(row.getPostId());
        }
        return ids;
    }

    @Override
    public void deleteOne(UUID userId, UUID reelViewId) {
        // We don't store a separate lookup table for reel views — scan the
        // user's recent slice and remove the matching row. Reel-views are
        // typically short windows so this is cheap.
        for (ReelViewEntity row : reelRepo.firstPage(userId, 500)) {
            if (reelViewId.equals(row.getReelViewId())) {
                reelRepo.delete(row.getUserId(), row.getCreatedAt(), reelViewId);
                return;
            }
        }
        log.debug("[REEL] delete {} miss (not in recent 500) — silently ignored", reelViewId);
    }

    @Override
    public int deleteAll(UUID userId) {
        final int BATCH = 200;
        int deleted = 0;
        while (true) {
            List<ReelViewEntity> page = reelRepo.firstPage(userId, BATCH);
            if (page.isEmpty()) break;
            for (ReelViewEntity row : page) {
                try {
                    reelRepo.delete(row.getUserId(), row.getCreatedAt(), row.getReelViewId());
                    deleted++;
                } catch (Exception ignored) { /* best-effort */ }
            }
            if (page.size() < BATCH) break;
        }
        return deleted;
    }
}
