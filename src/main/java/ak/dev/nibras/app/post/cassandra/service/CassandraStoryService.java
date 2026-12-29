package ak.dev.nibras.app.post.cassandra.service;

import ak.dev.nibras.app.common.exception.ResourceNotFoundException;
import ak.dev.nibras.app.common.messages.PostMessages;
import ak.dev.nibras.app.post.cassandra.entity.StoryByAuthorEntity;
import ak.dev.nibras.app.post.cassandra.entity.StoryLookupEntity;
import ak.dev.nibras.app.post.cassandra.entity.StoryViewEntity;
import ak.dev.nibras.app.post.cassandra.repository.StoryByAuthorRepository;
import ak.dev.nibras.app.post.cassandra.repository.StoryLookupRepository;
import ak.dev.nibras.app.post.cassandra.repository.StoryViewRepository;
import ak.dev.nibras.app.moderation.enums.ModeratedEntityType;
import ak.dev.nibras.app.moderation.service.ModerationOutcome;
import ak.dev.nibras.app.moderation.service.ModerationSubmission;
import ak.dev.nibras.app.post.enums.StoryLifetime;
import ak.dev.nibras.app.user.repository.UserFollowRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.cassandra.core.CassandraOperations;
import org.springframework.data.cassandra.core.InsertOptions;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Cassandra-backed stories.
 *
 * Schema design recap:
 *   • stories_by_author   ← author partition, clustered DESC by created_at,
 *                            with default_time_to_live = 86400 (24h auto-expire)
 *   • story_lookup        ← point-read by story_id (also TTL'd 24h)
 *   • story_views_by_story ← viewer log, TTL'd 24h
 *
 * Visibility resolution:
 *   PUBLIC          everyone (anon ok)
 *   FOLLOWERS_ONLY  viewer must follow author (Postgres UserFollow check)
 *   CLOSE_FRIENDS   viewer must be on author's close-friends list (Cassandra)
 *   ONLY_ME         viewer == author
 *
 * The viewer-list endpoints (who saw my story) deliberately stream the most
 * recent viewers — sorting in Cassandra at the partition level is free since
 * story_views_by_story is clustered DESC.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class CassandraStoryService {

    private final StoryByAuthorRepository storyRepo;
    private final ak.dev.nibras.app.media.service.MediaVariantHydrator variantHydrator;
    private final ak.dev.nibras.app.media.service.MediaIngestService mediaIngest;
    private final StoryLookupRepository   storyLookupRepo;
    private final StoryViewRepository     storyViewRepo;
    private final CloseFriendsService     closeFriendsService;
    private final UserFollowRepository    userFollowRepo;
    private final CassandraStoryPollService pollService;
    private final ak.dev.nibras.app.post.realtime.StoryTrayRealtimePublisher trayPublisher;
    /** Automated text moderation (docs/moderation/) — replaces the direct blocklist call. */
    private final ak.dev.nibras.app.moderation.service.ContentModerationService contentModeration;
    /**
     * Used to write with explicit per-row {@code USING TTL <seconds>}, so the
     * 8 / 16 / 24-hour story windows actually expire at the row level — the
     * Spring-Data repository {@code save()} writes use the table's
     * {@code default_time_to_live} (24h), which can't be varied per-row.
     */
    private final CassandraOperations     cassandraOps;
    /**
     * Highlights snapshot a story's mediaUrl/thumbnailUrl (the same stored file, not a copy), so a delete must not
     * remove media a highlight still shows. Optional so unit tests that build the service without them keep working.
     */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private ak.dev.nibras.app.post.cassandra.repository.HighlightByAuthorRepository highlightRepo;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private ak.dev.nibras.app.post.cassandra.repository.StoryInHighlightRepository storyInHighlightRepo;

    // ── Create / delete ─────────────────────────────────────────────────────

    /**
     * Legacy entry point — no lifetime supplied, defaults to {@link StoryLifetime#DEFAULT}
     * (24h). Kept so existing callers don't have to change at once.
     */
    public StoryByAuthorEntity createStory(UUID authorId, String storyType,
                                           String visibility, String mediaUrl,
                                           String thumbnailUrl, String textContent) {
        return createStory(authorId, storyType, visibility, mediaUrl, thumbnailUrl,
                textContent, StoryLifetime.DEFAULT);
    }

    /**
     * Create a story that auto-deletes after {@code lifetime} (8h / 16h / 24h).
     *
     * <p>The TTL is applied per-row via {@code INSERT … USING TTL} on both
     * {@code stories_by_author} (the author-partition row the tray reads) and
     * {@code story_lookup} (the point-read lookup). After {@code lifetime}
     * Cassandra tombstones both rows and they disappear from every read
     * surface — no expiry job, no orphan rows, no read-time filter.</p>
     *
     * <p>{@code expiresAt} on the row is kept in sync with the chosen TTL so
     * the UI (story tray ring, "expires in N hours" badge) renders correctly
     * without re-deriving from the table TTL.</p>
     */
    public StoryByAuthorEntity createStory(UUID authorId, String storyType,
                                           String visibility, String mediaUrl,
                                           String thumbnailUrl, String textContent,
                                           StoryLifetime lifetime) {
        return createStory(authorId, storyType, visibility, mediaUrl, thumbnailUrl,
                textContent, lifetime, null);
    }

    /** Full variant carrying the media pipeline asset id (multipart uploads). */
    public StoryByAuthorEntity createStory(UUID authorId, String storyType,
                                           String visibility, String mediaUrl,
                                           String thumbnailUrl, String textContent,
                                           StoryLifetime lifetime, String mediaAssetId) {
        return createStory(authorId, storyType, visibility, mediaUrl, thumbnailUrl, textContent, lifetime, mediaAssetId,
                null, null, null, null);
    }

    /**
     * Create flow (docs/create/CREATE_FLOW.md section 7.2): the same story plus the author's display choices for its one
     * item — {@code fitMode} (FIT, FILL, EXPAND, PAN), where a FILL crop stays centered, and the alt text. All nullable.
     */
    public StoryByAuthorEntity createStory(UUID authorId, String storyType,
                                           String visibility, String mediaUrl,
                                           String thumbnailUrl, String textContent,
                                           StoryLifetime lifetime, String mediaAssetId,
                                           String fitMode, Double focalX, Double focalY, String altText) {
        return createStory(authorId, storyType, visibility, mediaUrl, thumbnailUrl, textContent, lifetime, mediaAssetId,
                fitMode, focalX, focalY, altText, null);
    }

    /**
     * Same, with a story id chosen by the caller so a retry after a crash is idempotent (Create flow, docs/create/CREATE_FLOW.md
     * 10.6). When the story already exists (its lookup row, or its author row when the crash fell between the two writes) that
     * story is returned and nothing is written twice.
     */
    public StoryByAuthorEntity createStory(UUID authorId, String storyType,
                                           String visibility, String mediaUrl,
                                           String thumbnailUrl, String textContent,
                                           StoryLifetime lifetime, String mediaAssetId,
                                           String fitMode, Double focalX, Double focalY, String altText, UUID fixedStoryId) {
        if (lifetime == null) lifetime = StoryLifetime.DEFAULT;
        UUID    storyId = fixedStoryId != null ? fixedStoryId : UUID.randomUUID();
        if (fixedStoryId != null) {
            StoryByAuthorEntity prior = adoptStory(authorId, fixedStoryId, lifetime);
            if (prior != null) return prior;
        }
        Instant now     = Instant.now();
        Instant expires = now.plus(lifetime.duration());

        // Automated moderation (docs/moderation/). Stories get the shortest hold
        // ceiling and a fail-open-shadow fallback: a 24h story that spends its
        // whole life in a review queue has effectively been deleted, so
        // availability wins over the small residual risk here (§5.3, §5.6).
        ModerationOutcome moderation = contentModeration.submitOrThrow(
                ModerationSubmission.of(ModeratedEntityType.STORY, storyId.toString(), authorId)
                        .field("caption", textContent));

        StoryByAuthorEntity row = StoryByAuthorEntity.builder()
                .authorId(authorId)
                .createdAt(now)
                .storyId(storyId)
                .storyType(storyType)
                .visibility(visibility)
                .mediaUrl(mediaUrl)
                .thumbnailUrl(thumbnailUrl)
                .mediaAssetId(mediaAssetId)
                .textContent(textContent)
                .fitMode(fitMode).focalX(focalX).focalY(focalY).altText(altText)
                .expiresAt(expires)
                .moderationStatus(moderation.held() ? moderation.status().name() : null)
                .build();

        // Per-row TTL: overrides the table's default_time_to_live for this
        // insert only, so 8h / 16h stories actually disappear at their
        // chosen window. The same TTL is applied to the lookup row so the
        // point-read view dies with the author-partition row.
        InsertOptions ttlOpts = InsertOptions.builder()
                .ttl(lifetime.ttlSeconds())
                .build();
        cassandraOps.insert(row, ttlOpts);
        cassandraOps.insert(StoryLookupEntity.builder()
                .storyId(storyId).authorId(authorId)
                .createdAt(now).visibility(visibility)
                .expiresAt(expires)
                .moderationStatus(moderation.held() ? moderation.status().name() : null)
                .build(), ttlOpts);

        refreshTrayIndex(authorId);                              // playback: the author now has an active story for the tray
        return row;
    }

    /** The story a previous, interrupted attempt already wrote (null when there is none); repairs a missing lookup row. */
    private StoryByAuthorEntity adoptStory(UUID authorId, UUID storyId, StoryLifetime lifetime) {
        try {
            StoryLookupEntity meta = storyLookupRepo.findById(storyId).orElse(null);
            if (meta != null) {
                log.info("[STORY] {} already exists (a retry after an interrupted create): adopted", storyId);
                return StoryByAuthorEntity.builder().authorId(meta.getAuthorId()).createdAt(meta.getCreatedAt()).storyId(storyId)
                        .visibility(meta.getVisibility()).expiresAt(meta.getExpiresAt()).moderationStatus(meta.getModerationStatus()).build();
            }
            for (StoryByAuthorEntity row : storyRepo.activeStories(authorId)) {
                if (storyId.equals(row.getStoryId())) {
                    InsertOptions ttlOpts = InsertOptions.builder().ttl(lifetime.ttlSeconds()).build();
                    cassandraOps.insert(StoryLookupEntity.builder().storyId(storyId).authorId(authorId).createdAt(row.getCreatedAt())
                            .visibility(row.getVisibility()).expiresAt(row.getExpiresAt()).moderationStatus(row.getModerationStatus())
                            .build(), ttlOpts);
                    log.info("[STORY] {} was half written (no lookup row): completed", storyId);
                    return row;
                }
            }
        } catch (RuntimeException e) {
            log.warn("[STORY] could not look for an earlier attempt of {}: {}", storyId, e.getMessage());
        }
        return null;
    }

    /**
     * Author-only delete. The TTL would clean up in 24h anyway, but explicit
     * delete supports "I changed my mind" before then.
     *
     * <p>Cleans up:
     * <ul>
     *   <li>{@code stories_by_author} + {@code story_lookup} canonical rows.</li>
     *   <li>Attached poll (all 5 tables) via
     *       {@link CassandraStoryPollService#deletePollFor(UUID)}.</li>
     *   <li>Pushes {@code STORY_REMOVED} on the story-tray channel to every
     *       viewer whose tray ring this story lit (visibility-aware: PUBLIC
     *       / FOLLOWERS_ONLY → all followers; CLOSE_FRIENDS → close-friends
     *       list; ONLY_ME → just the author themselves) so the ring greys
     *       out without a refresh.</li>
     * </ul>
     * Story views are intentionally left to TTL (24h) — they're per-storyId
     * analytics, no cross-table reads, and proactive cleanup adds latency to
     * the HTTP response with no user-visible benefit.</p>
     *
     * <p>The cleanup phases are best-effort and isolated — a failure in one
     * doesn't block the others. The story-side delete itself is the only
     * non-negotiable step (and runs first).</p>
     */
    public void deleteStory(UUID storyId, UUID actorId) {
        deleteStory(storyId, actorId, false);
    }

    /**
     * @param takedown {@code true} for a moderation rejection or an admin removal: the media is deleted even when a
     *                 highlight still shows it (the content broke policy, so no copy may stay served). An author's own
     *                 delete ({@code false}) keeps media that one of their highlights still shows.
     */
    public void deleteStory(UUID storyId, UUID actorId, boolean takedown) {
        log.info("[STORY] delete requested storyId={} actor={}", storyId, actorId);

        StoryLookupEntity meta = storyLookupRepo.findById(storyId).orElse(null);
        if (meta == null) {
            // PREVIOUS bug: this branch returned silently → controller wrapped
            // the silent return in 204 NO_CONTENT → frontend interpreted it
            // as "delete succeeded" even though nothing was tombstoned.
            // Now we surface a 404 so the client can distinguish "already
            // gone / never existed" from "deleted just now". This is hit in
            // three real situations:
            //   1. The story_lookup row's TTL has fired but stories_by_author
            //      hasn't been tombstoned yet (per-row TTL, not atomic across tables).
            //   2. Re-issued delete on a story that was already removed.
            //   3. The story_lookup row was never written (e.g. an existing
            //      keyspace missing the `expires_at` column rejects the insert).
            log.warn("[STORY] delete miss — no story_lookup row for storyId={} actor={}",
                    storyId, actorId);
            throw new ResourceNotFoundException("Story", "id", storyId);
        }
        if (!meta.getAuthorId().equals(actorId)) {
            log.warn("[STORY] delete forbidden — storyId={} owned by {} but actor is {}",
                    storyId, meta.getAuthorId(), actorId);
            throw new SecurityException(PostMessages.STORY_DELETE_AUTHOR_ONLY_MSG);
        }

        UUID   authorId   = meta.getAuthorId();
        String visibility = meta.getVisibility();

        // Core delete — must happen first so the HTTP path completes quickly
        // even if downstream cleanup hiccups.
        // Capture the media asset id before the row is tombstoned so the
        // stored renditions can be removed too. (TTL-expired stories skip this
        // path — their orphaned objects are the admin reconcile job's business.)
        String mediaAssetId = null;
        try {
            mediaAssetId = storyRepo.activeStories(authorId).stream()
                    .filter(s -> storyId.equals(s.getStoryId()))
                    .map(StoryByAuthorEntity::getMediaAssetId)
                    .filter(java.util.Objects::nonNull)
                    .findFirst().orElse(null);
        } catch (Exception e) {
            log.warn("[STORY] media-asset lookup for {} failed: {}", storyId, e.getMessage());
        }

        storyRepo.delete(authorId, meta.getCreatedAt(), storyId);
        storyLookupRepo.deleteById(storyId);
        refreshTrayIndex(authorId);
        log.info("[STORY] tombstoned stories_by_author + story_lookup for storyId={}", storyId);

        UUID assetId = ak.dev.nibras.app.media.service.MediaVariantHydrator.parseAssetId(mediaAssetId);
        if (assetId != null && !takedown && shownInAHighlight(authorId, storyId, assetId)) {
            log.info("[STORY] keeping media {} of deleted story {}: a highlight still shows it", assetId, storyId);
        } else if (assetId != null) {
            try {
                mediaIngest.deleteAsset(assetId);
            } catch (Exception e) {
                log.warn("[STORY] media asset delete for {} failed: {}", storyId, e.getMessage());
            }
        }

        // Poll cleanup (no-op when the story had no poll).
        try {
            pollService.deletePollFor(storyId);
        } catch (Exception e) {
            log.warn("[STORY] poll cleanup for {} failed: {}", storyId, e.getMessage());
        }

        // Tray fan-out — STORY_REMOVED to every viewer whose ring was lit.
        try {
            broadcastStoryRemoved(authorId, storyId, visibility);
        } catch (Exception e) {
            log.warn("[STORY] tray fan-out for {} failed: {}", storyId, e.getMessage());
        }
    }

    /**
     * True when one of the author's highlights holds this story (stories_in_highlight snapshots reuse its media URLs)
     * or uses its media as the highlight cover. Only the author can add their story to a highlight, and only to their
     * own, so the author's highlights are the whole search space. Fails safe: if the check cannot run, the media is
     * kept — an orphaned file is cheaper than a blank highlight frame.
     */
    private boolean shownInAHighlight(UUID authorId, UUID storyId, UUID assetId) {
        if (highlightRepo == null || storyInHighlightRepo == null) return false;
        try {
            String asset = assetId.toString();
            for (ak.dev.nibras.app.post.cassandra.entity.HighlightByAuthorEntity h : highlightRepo.listFor(authorId)) {
                if (h.getCoverUrl() != null && h.getCoverUrl().contains(asset)) return true;
                for (ak.dev.nibras.app.post.cassandra.entity.StoryInHighlightEntity item : storyInHighlightRepo.listFor(h.getHighlightId())) {
                    if (storyId.equals(item.getStoryId())) return true;
                }
            }
            return false;
        } catch (Exception e) {
            log.warn("[STORY] highlight check for {} failed, keeping its media: {}", storyId, e.getMessage());
            return true;
        }
    }

    /** Visibility-aware fan-out — same shape as the publish-time NEW_STORY
     *  push but with {@link ak.dev.nibras.app.post.realtime.StoryTrayEventType#STORY_REMOVED}. */
    private void broadcastStoryRemoved(UUID authorId, UUID storyId, String visibility) {
        ak.dev.nibras.app.post.realtime.StoryTrayEvent event =
                ak.dev.nibras.app.post.realtime.StoryTrayEvent.builder()
                        .eventType(ak.dev.nibras.app.post.realtime.StoryTrayEventType.STORY_REMOVED)
                        .authorId(authorId)
                        .storyId(storyId)
                        .build();

        // Always notify the author — their own tray reflects own stories.
        publishSafe(authorId, event);

        if (visibility == null || "ONLY_ME".equals(visibility)) return;

        if ("CLOSE_FRIENDS".equals(visibility)) {
            for (ak.dev.nibras.app.post.cassandra.entity.CloseFriendEntity cf
                    : closeFriendsService.listFor(authorId)) {
                publishSafe(cf.getFriendId(), event);
            }
            return;
        }

        // PUBLIC, FOLLOWERS_ONLY → all followers, keyset-paged so a celebrity
        // delete doesn't OOM. Capped at 50k recipients (same ceiling as the
        // publish-side fan-out cited in the trending-digest job).
        final int pageSize = 500;
        final int totalCap = 50_000;
        int delivered = 0;
        UUID after    = null;
        while (delivered < totalCap) {
            List<UUID> batch = (after == null)
                    ? userFollowRepo.findFollowerIds(authorId,
                            org.springframework.data.domain.PageRequest.of(0, pageSize))
                    : userFollowRepo.findFollowerIdsAfter(authorId, after,
                            org.springframework.data.domain.PageRequest.of(0, pageSize));
            if (batch.isEmpty()) break;
            for (UUID followerId : batch) {
                publishSafe(followerId, event);
                delivered++;
            }
            after = batch.get(batch.size() - 1);
            if (batch.size() < pageSize) break;
        }
    }

    private void publishSafe(UUID viewerId,
                             ak.dev.nibras.app.post.realtime.StoryTrayEvent event) {
        try { trayPublisher.publish(viewerId, event); }
        catch (Exception e) {
            log.debug("[STORY] tray publish to {} skipped: {}", viewerId, e.getMessage());
        }
    }

    // ── Read with visibility filter ─────────────────────────────────────────

    /**
     * Active stories for an author, filtered by what {@code viewerId} can see.
     * Pass {@code null} for anon viewers — they'll only see PUBLIC.
     */
    public List<StoryByAuthorEntity> activeStoriesFor(UUID authorId, UUID viewerId) {
        List<StoryByAuthorEntity> raw = storyRepo.activeStories(authorId);
        List<StoryByAuthorEntity> visible = new ArrayList<>(raw.size());
        for (StoryByAuthorEntity s : raw) {
            if (canView(s, viewerId)) visible.add(s);
        }
        enrichVariants(visible);
        return visible;
    }

    /** One bulk variant load per page; entities carry the map as transients. */
    private void enrichVariants(List<StoryByAuthorEntity> stories) {
        var assetIds = new java.util.HashSet<UUID>();
        for (StoryByAuthorEntity s : stories) {
            UUID id = ak.dev.nibras.app.media.service.MediaVariantHydrator.parseAssetId(s.getMediaAssetId());
            if (id != null) assetIds.add(id);
        }
        if (assetIds.isEmpty()) return;
        var sets = variantHydrator.load(assetIds);
        for (StoryByAuthorEntity s : stories) {
            UUID id = ak.dev.nibras.app.media.service.MediaVariantHydrator.parseAssetId(s.getMediaAssetId());
            var set = id == null ? null : sets.get(id);
            if (set == null) continue;
            s.setVariants(set.variants());
            s.setMediaProcessing(set.processing());
            s.setThumbhash(set.thumbhash());
            s.setDominantColor(set.dominantColor());
            s.setBlurhash(set.blurhash());
            s.setMediaWidth(set.width());
            s.setMediaHeight(set.height());
            s.setMediaDurationMs(set.durationMs());
            if (set.width() != null && set.height() != null && set.width() > 0 && set.height() > 0) {
                s.setAspectRatio(Math.round((double) set.width() / set.height() * 10_000.0) / 10_000.0);   // create flow, additive
            }
        }
    }

    /** Private accounts (docs/privacy/PRIVATE_ACCOUNTS.md §2): their stories are for approved followers only. */
    private ak.dev.nibras.app.user.privacy.PrivateAccounts privateAccounts = ak.dev.nibras.app.user.privacy.PrivateAccounts.NONE;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setPrivateAccounts(@org.springframework.context.annotation.Lazy ak.dev.nibras.app.user.privacy.PrivateAccounts privateAccounts) {
        if (privateAccounts != null) this.privateAccounts = privateAccounts;
    }

    /** Story playback (docs/stories/STORY_PLAYBACK.md): the tray index and the author's "hide my stories from" list. */
    private ak.dev.nibras.app.post.story.StoryActiveIndex trayIndex;
    private ak.dev.nibras.app.post.story.StoryAudienceGuard audienceGuard;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setTrayIndex(@org.springframework.context.annotation.Lazy ak.dev.nibras.app.post.story.StoryActiveIndex trayIndex) {
        this.trayIndex = trayIndex;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setAudienceGuard(@org.springframework.context.annotation.Lazy ak.dev.nibras.app.post.story.StoryAudienceGuard audienceGuard) {
        this.audienceGuard = audienceGuard;
    }

    private void refreshTrayIndex(UUID authorId) {
        try { if (trayIndex != null) trayIndex.refresh(authorId); }
        catch (Exception e) { log.debug("[STORY] tray index refresh skipped: {}", e.getMessage()); }
    }

    public boolean canView(StoryByAuthorEntity story, UUID viewerId) {
        // Automated moderation gate, evaluated BEFORE audience visibility: a held
        // story is invisible to everyone but its author no matter who the author
        // shared it with. NULL means "predates moderation / cleared".
        //
        // recordView reconstructs a synthetic entity carrying only authorId and
        // visibility, so moderationStatus is null there and this correctly
        // no-ops on that path — a view of an already-visible story.
        String moderation = story.getModerationStatus();
        if (moderation != null && !moderation.isBlank()
                && !"APPROVED".equalsIgnoreCase(moderation)
                && !story.getAuthorId().equals(viewerId)) {
            return false;
        }

        // A private account's stories: owner and approved followers only, whatever the story's own audience.
        try {
            if (!privateAccounts.canSee(viewerId, story.getAuthorId())) return false;
        } catch (Exception e) {
            log.debug("[STORY] private-account check failed: {}", e.getMessage());
            return false;                                             // fail closed
        }

        // The author may hide their stories from specific people, whatever the audience.
        if (viewerId != null && !viewerId.equals(story.getAuthorId()) && audienceGuard != null) {
            try {
                if (audienceGuard.isHiddenFrom(story.getAuthorId(), viewerId)) return false;
            } catch (Exception e) {
                log.debug("[STORY] hide-from check failed: {}", e.getMessage());
                return false;                                         // fail closed
            }
        }

        String v = story.getVisibility();
        if (v == null || "PUBLIC".equals(v)) return true;
        if (viewerId == null) return false;
        if (viewerId.equals(story.getAuthorId())) return true;       // own story
        if ("ONLY_ME".equals(v)) return false;
        if ("FOLLOWERS_ONLY".equals(v)) {
            try {
                return userFollowRepo.isFollowing(viewerId, story.getAuthorId());
            } catch (Exception e) {
                log.debug("[STORY] follow check failed: {}", e.getMessage());
                return false;
            }
        }
        if ("CLOSE_FRIENDS".equals(v)) {
            return closeFriendsService.isCloseFriend(story.getAuthorId(), viewerId);
        }
        return false;
    }

    // ── Viewer log ──────────────────────────────────────────────────────────

    /** Record that {@code viewerId} watched a story. Visibility is enforced
     *  before recording — silent reject if not allowed.
     *
     *  <p>The view row is TTL'd to the parent story's remaining lifetime,
     *  so an 8h story's view log dies with the story instead of lingering
     *  for the table-default 24h. Old lookup rows (no {@code expiresAt})
     *  fall back to {@link StoryLifetime#DEFAULT}.</p>
     */
    /**
     * Visibility of a story by id (PA-B): the same rules as {@link #canView} — moderation hold, private account,
     * audience — read from the story lookup row. An unknown or expired story is not visible.
     */
    public boolean canViewStory(UUID storyId, UUID viewerId) {
        if (storyId == null) return false;
        StoryLookupEntity meta;
        try { meta = storyLookupRepo.findById(storyId).orElse(null); }
        catch (Exception e) { log.debug("[STORY] lookup failed: {}", e.getMessage()); return false; }   // fail closed
        if (meta == null || meta.getAuthorId() == null) return false;
        if (meta.getExpiresAt() != null && meta.getExpiresAt().isBefore(Instant.now())
                && !meta.getAuthorId().equals(viewerId)) return false;
        StoryByAuthorEntity story = new StoryByAuthorEntity();
        story.setAuthorId(meta.getAuthorId());
        story.setVisibility(meta.getVisibility());
        story.setModerationStatus(meta.getModerationStatus());
        return canView(story, viewerId);
    }

    public void recordView(UUID storyId, UUID viewerId) {
        StoryLookupEntity meta = storyLookupRepo.findById(storyId).orElse(null);
        if (meta == null) return;
        if (meta.getAuthorId().equals(viewerId)) return;   // don't log self-views

        StoryByAuthorEntity story = new StoryByAuthorEntity();
        story.setAuthorId(meta.getAuthorId());
        story.setVisibility(meta.getVisibility());
        if (!canView(story, viewerId)) return;

        Instant now = Instant.now();
        int ttl = remainingTtlSeconds(meta.getExpiresAt(), now);
        cassandraOps.insert(StoryViewEntity.builder()
                .storyId(storyId)
                .viewedAt(now)
                .viewerId(viewerId)
                .build(), InsertOptions.builder().ttl(ttl).build());
    }

    /**
     * Seconds left until {@code expiresAt}, clamped to at least 1 (Cassandra
     * rejects TTL=0 with "TTL must be greater than 0"). Returns the default
     * 24h lifetime when {@code expiresAt} is null — old story_lookup rows
     * pre-date the {@code expires_at} column.
     */
    private static int remainingTtlSeconds(Instant expiresAt, Instant now) {
        if (expiresAt == null) return StoryLifetime.DEFAULT.ttlSeconds();
        long secs = expiresAt.getEpochSecond() - now.getEpochSecond();
        if (secs <= 0L) return 1;
        if (secs > Integer.MAX_VALUE) return Integer.MAX_VALUE;
        return (int) secs;
    }

    /** Exposed for callers in the same package (e.g. {@link CassandraStoryPollService}). */
    int remainingTtlForStory(Instant expiresAt) {
        return remainingTtlSeconds(expiresAt, Instant.now());
    }

    /**
     * Viewer log — AUTHOR ONLY. Who watched your story is private to you
     * (Instagram semantics); without this check any caller could pull any
     * story's viewer list — a privacy leak and social-graph scraping vector.
     */
    public List<StoryViewEntity> viewersFor(UUID storyId, UUID requesterId, int pageSize) {
        StoryLookupEntity meta = storyLookupRepo.findById(storyId).orElse(null);
        if (meta == null) return List.of();
        if (requesterId == null || !requesterId.equals(meta.getAuthorId())) {
            throw new SecurityException(PostMessages.VIEWER_LOG_AUTHOR_ONLY_MSG);
        }
        return storyViewRepo.recent(storyId, pageSize);
    }
}
