package ak.dev.nibras.app.post.actions;

import ak.dev.nibras.app.admin.content.AdminContentService;
import ak.dev.nibras.app.admin.ops.JobPauseRegistry;
import ak.dev.nibras.app.admin.ops.JobRunRecorder;
import ak.dev.nibras.app.common.cache.RateLimiter;
import ak.dev.nibras.app.common.exception.AppException;
import ak.dev.nibras.app.common.exception.BadRequestException;
import ak.dev.nibras.app.common.exception.ForbiddenException;
import ak.dev.nibras.app.common.exception.ResourceNotFoundException;
import ak.dev.nibras.app.create.layout.LayoutService;
import ak.dev.nibras.app.create.layout.PostLayoutService;
import ak.dev.nibras.app.create.postsettings.PostSettingsService;
import ak.dev.nibras.app.feed.reels.viewer.ReelMetaStore;
import ak.dev.nibras.app.media.config.MediaProperties;
import ak.dev.nibras.app.media.entity.MediaAsset;
import ak.dev.nibras.app.media.enums.MediaAssetType;
import ak.dev.nibras.app.media.enums.MediaStatus;
import ak.dev.nibras.app.media.repository.MediaAssetRepository;
import ak.dev.nibras.app.media.service.MediaIngestService;
import ak.dev.nibras.app.moderation.safety.MediaHoldService;
import ak.dev.nibras.app.admin.moderation.ModerationRecorder;
import ak.dev.nibras.app.admin.support.AdminAuditor;
import ak.dev.nibras.app.post.cassandra.entity.PostByIdEntity;
import ak.dev.nibras.app.post.cassandra.repository.*;
import ak.dev.nibras.app.post.cassandra.service.CassandraPostService;
import ak.dev.nibras.app.post.cassandra.service.PostHydrator;
import ak.dev.nibras.app.post.dto.PostResponse;
import ak.dev.nibras.app.settings.safety.repository.ReportRepository;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/**
 * Regression tests for the two independent reviews of the backend (docs/post-actions/REVIEW_BACKEND.md, LIVE_TEST.md): one test
 * (or more) per fix, named after what must never happen again.
 */
class PostReviewFixesTest {

    static final ObjectMapper JSON = new ObjectMapper();
    final Instant day0 = Instant.parse("2026-12-01T04:00:00Z");

    PostWorld w;
    PostPurgeService purge;
    PostPurgeQueue queue = mock(PostPurgeQueue.class);
    MediaIngestService ingest = mock(MediaIngestService.class);
    PostCoverRefs coverRefs = mock(PostCoverRefs.class);
    ReportRepository reports = mock(ReportRepository.class);
    ThreadPoolTaskExecutor executor = mock(ThreadPoolTaskExecutor.class);

    @BeforeEach
    @SuppressWarnings("unchecked")
    void wire() {
        w = new PostWorld();
        purge = mock(PostPurgeService.class, CALLS_REAL_METHODS);
        ObjectProvider<ReelMetaStore> provider = mock(ObjectProvider.class);
        set("postByIdRepo", w.byId); set("commentByPostRepo", mock(CommentByPostRepository.class));
        set("commentReactionRepo", mock(CommentReactionRepository.class)); set("commentCounterRepo", mock(CommentCounterRepository.class));
        set("replyByCommentRepo", mock(ReplyByCommentRepository.class)); set("reactionByPostRepo", mock(ReactionByPostRepository.class));
        set("saveLookupRepo", mock(SaveLookupRepository.class)); set("saveByUserRepo", mock(SaveByUserRepository.class));
        set("viewByPostRepo", mock(ViewByPostRepository.class)); set("shareByPostRepo", mock(ShareByPostRepository.class));
        set("mediaByPostRepo", mock(MediaByPostRepository.class)); set("postCounterRepo", mock(PostCounterRepository.class));
        set("deletedIndex", w.deletedIndex);
        set("notificationRepo", mock(ak.dev.nibras.app.user.repository.NotificationRepository.class)); set("mediaIngest", ingest);
        set("queue", queue); set("lwt", w.lwt); set("mediaPurger", mock(MediaPurger.class)); set("audit", w.audit); set("reports", reports);
        set("taskExecutor", executor); set("jdbc", mock(NamedParameterJdbcTemplate.class)); set("reelMeta", provider);
        set("coverRefs", coverRefs);
        ReflectionTestUtils.setField(w.service, "purger", purge);
        ReflectionTestUtils.setField(w.service, "purgeQueue", queue);
    }

    private void set(String field, Object v) { ReflectionTestUtils.setField(purge, field, v); }

    private PostByIdEntity deleted(String text) {
        PostByIdEntity p = w.text(text);
        p.setStatus("DELETED"); p.setStatusBeforeDelete("PUBLISHED"); p.setDeletedAt(day0); p.setPurgeAfter(day0.plus(Duration.ofDays(30)));
        return p;
    }

    // ── LIVE BUG 1: delete forever, then an immediate restore ─────────────

    @Test
    void restoreRightAfterDeleteForeverIs404AndTheRowStaysHidden() {
        PostByIdEntity p = deleted("gone for good");
        w.service.deleteForever(p.getId(), w.author);
        assertThat(w.row(p.getId()).getStatus()).isEqualTo("DELETED");
        assertThat(w.row(p.getId()).getStatusBeforeDelete()).as("claimed before delete-forever returned").isNull();
        assertThatThrownBy(() -> w.service.restorePost(p.getId(), w.author)).isInstanceOf(ResourceNotFoundException.class);
        assertThat(w.row(p.getId()).getStatus()).isEqualTo("DELETED");
        assertThat(w.service.recentlyDeleted(w.author, null, 20).items()).isEmpty();
        verify(w.deletedIndex).deleteRow(w.author, day0, p.getId());
    }

    @Test
    void deleteForeverTwiceIsHarmless() {
        PostByIdEntity p = deleted("gone for good");
        w.service.deleteForever(p.getId(), w.author);
        w.service.deleteForever(p.getId(), w.author);
        verify(w.audit, times(1)).record(eq(p.getId()), eq(w.author), eq(PostActionAudit.PURGE), eq(List.of("deleteForever")));
    }

    // ── HIGH 2: purge against restore, both orders ────────────────────────

    @Test
    void restoreFirstThenPurgeLeavesTheLivePostAlone() {
        PostByIdEntity p = deleted("my words");
        w.service.restorePost(p.getId(), w.author);
        assertThat(purge.purge(p.getId(), true, Instant.now().plus(Duration.ofDays(40)))).isEqualTo(PostPurgeService.Result.GONE);
        assertThat(w.row(p.getId()).getTextContent()).isEqualTo("my words");
        assertThat(w.row(p.getId()).getStatus()).isEqualTo("PUBLISHED");
        verify(queue, atLeastOnce()).cancel(p.getId());
    }

    @Test
    void purgeFirstThenRestoreCannotBringItBack() {
        PostByIdEntity p = deleted("my words");
        purge.purge(p.getId(), true);
        assertThat(w.row(p.getId()).getTextContent()).isNull();
        assertThatThrownBy(() -> w.service.restorePost(p.getId(), w.author)).isInstanceOf(ResourceNotFoundException.class);
        assertThat(w.row(p.getId()).getStatus()).isEqualTo("DELETED");
    }

    @Test
    void aPurgeThatClaimsBetweenTheRestoresReadAndWriteWins() {
        PostByIdEntity p = deleted("my words");
        w.raceBeforeNextWrite = stored -> purge.claim(p.getId(), null);               // the purge claims after the restore read the row
        assertThatThrownBy(() -> w.service.restorePost(p.getId(), w.author)).isInstanceOf(ResourceNotFoundException.class);
        assertThat(w.row(p.getId()).getStatus()).isEqualTo("DELETED");
        assertThat(w.row(p.getId()).getStatusBeforeDelete()).isNull();
    }

    @Test
    void aRestoreThatWinsBetweenThePurgesReadAndClaimMakesThePurgeStandDown() {
        PostByIdEntity p = deleted("my words");
        w.raceBeforeNextWrite = stored -> {                                                 // somebody restored in the gap
            stored.setStatus("PUBLISHED"); stored.setStatusBeforeDelete(null); stored.setVersion(5L);
        };
        assertThat(purge.purge(p.getId(), true)).isEqualTo(PostPurgeService.Result.GONE);
        assertThat(w.row(p.getId()).getTextContent()).as("a live post is never scrubbed").isEqualTo("my words");
    }

    @Test
    void aTakedownThatLandsAfterTheClaimIsNeverScrubbed() {
        PostByIdEntity p = deleted("evidence");
        doAnswer(i -> { w.row(p.getId()).setStatus("REMOVED"); return null; }).when(queue).markFilesPending(any(), any(), anyList());
        p.setMediaUrls(List.of("/api/v1/media/media/" + UUID.randomUUID() + "/a.webp"));
        p.setMediaIds(List.of(UUID.randomUUID().toString()));
        purge.purge(p.getId(), true);
        assertThat(w.row(p.getId()).getTextContent()).as("scrub is conditional on status DELETED").isEqualTo("evidence");
        assertThat(w.row(p.getId()).getStatus()).isEqualTo("REMOVED");
    }

    @Test
    void theJobLeavesAPostThatWasDeletedAgainLaterAndPassesItsClockToThePurge() {
        PostByIdEntity p = deleted("again");
        p.setPurgeAfter(day0.plus(Duration.ofDays(60)));                                   // restored and deleted again: new 30 days
        assertThat(purge.purge(p.getId(), true, day0.plus(Duration.ofDays(31)))).isEqualTo(PostPurgeService.Result.GONE);
        assertThat(w.row(p.getId()).getTextContent()).isEqualTo("again");
        assertThat(w.row(p.getId()).getStatusBeforeDelete()).isEqualTo("PUBLISHED");
    }

    @Test
    void aPostPostponedByAnOpenReportGoesToTheBackOfTheQueue() {
        PostByIdEntity p = deleted("reported");
        var e = new PostPurgeQueue.Entry(p.getId(), w.author, p.getPurgeAfter(), "PENDING", false, null, List.of(), 0);
        when(queue.due(any(), anyInt())).thenReturn(List.of(e)).thenReturn(List.of());
        when(reports.hasOpenReport(any(), eq(p.getId()))).thenReturn(true);
        PostPurgeJob job = new PostPurgeJob(queue, purge, mock(JobRunRecorder.class), mock(JobPauseRegistry.class));
        ReflectionTestUtils.setField(job, "batch", 100);
        job.runOnce(day0.plus(Duration.ofDays(31)));
        verify(queue).checked(eq(p.getId()), any());
    }

    @Test
    void deleteForeverWithAnOpenReportRetriesTheHoldAndRefusesARestore() {
        PostByIdEntity p = deleted("reported");
        when(reports.hasOpenReport(any(), eq(p.getId()))).thenReturn(true);
        w.raceBeforeNextWrite = stored -> stored.setVersion(3L);                          // the first hold loses a race
        w.service.deleteForever(p.getId(), w.author);
        assertThat(w.row(p.getId()).getModeratorHold()).isTrue();
        verify(queue).hold(eq(p.getId()), eq(w.author), any());
        assertThatThrownBy(() -> w.service.restorePost(p.getId(), w.author)).isInstanceOf(ResourceNotFoundException.class);
    }

    // ── HIGH 1: a cover must be OUR url for an approved picture the author owns ──

    private OwnedAssets owned(String cdnBase, UUID asset, UUID owner, MediaAssetType type, MediaStatus status, boolean blocked) {
        MediaAssetRepository repo = mock(MediaAssetRepository.class);
        MediaAsset a = new MediaAsset();
        a.setId(asset); a.setOwnerId(owner); a.setType(type); a.setStatus(status);
        when(repo.findById(asset)).thenReturn(Optional.of(a));
        MediaProperties props = new MediaProperties();
        props.getServing().setCdnBase(cdnBase);
        OwnedAssets o = new OwnedAssets(repo, props);
        MediaHoldService holds = mock(MediaHoldService.class);
        when(holds.isAssetBlocked(asset)).thenReturn(blocked);
        ReflectionTestUtils.setField(o, "holds", holds);
        return o;
    }

    @Test
    void aForeignHostThatEmbedsAnOwnedAssetIdIsRefused() {
        UUID asset = UUID.randomUUID();
        OwnedAssets o = owned("https://cdn.nibras.example", asset, w.author, MediaAssetType.IMAGE, MediaStatus.READY, false);
        String key = "media/" + asset + "/cover.webp";
        assertThat(o.canonicalCover("https://evil.example/api/v1/media/" + key, w.author, null)).isEmpty();
        assertThat(o.canonicalCover("https://evil.example/" + key, w.author, null)).isEmpty();
        assertThat(o.canonicalCover("https://cdn.nibras.example.evil.example/api/v1/media/" + key, w.author, null)).isEmpty();
        assertThat(o.canonicalCover("https://cdn.nibras.example@evil.example/api/v1/media/" + key, w.author, null)).isEmpty();
        assertThat(o.canonicalCover("http://cdn.nibras.example/api/v1/media/" + key, w.author, null)).as("scheme must match").isEmpty();
        assertThat(o.canonicalCover("https://cdn.nibras.example:8443/api/v1/media/" + key, w.author, null)).as("port must match").isEmpty();
        assertThat(o.canonicalCover("https://cdn.nibras.example/api/v1/media/" + key + "?x=https://cdn.nibras.example", w.author, null)).isEmpty();
        assertThat(o.canonicalCover("/other/path/" + key, w.author, null)).isEmpty();
        assertThat(o.canonicalCover("//evil.example/api/v1/media/" + key, w.author, null)).isEmpty();
        assertThat(o.canonicalCover("/api/v1/media/../" + key, w.author, null)).isEmpty();
    }

    @Test
    void aRelativeProxyPathAndTheConfiguredCdnHostAreAcceptedAndStoredCanonically() {
        UUID asset = UUID.randomUUID();
        String key = "media/" + asset + "/cover.webp";
        OwnedAssets o = owned("https://cdn.nibras.example/", asset, w.author, MediaAssetType.IMAGE, MediaStatus.READY, false);
        assertThat(o.canonicalCover("/api/v1/media/" + key, w.author, null)).contains("/api/v1/media/" + key);
        assertThat(o.canonicalCover("https://cdn.nibras.example/api/v1/media/" + key, w.author, null)).as("CDN, PROXY mode").contains("/api/v1/media/" + key);
        assertThat(o.canonicalCover("https://CDN.nibras.example/" + key, w.author, null)).as("CDN, BUCKET mode").contains("/api/v1/media/" + key);
        OwnedAssets noCdn = owned("", asset, w.author, MediaAssetType.IMAGE, MediaStatus.READY, false);
        assertThat(noCdn.canonicalCover("/api/v1/media/" + key, w.author, null)).isPresent();
        assertThat(noCdn.canonicalCover("https://cdn.nibras.example/api/v1/media/" + key, w.author, null)).as("no CDN configured").isEmpty();
    }

    @Test
    void theAssetMustBelongToTheAuthorBeReadyAnImageAndNotBeHeld() {
        UUID asset = UUID.randomUUID();
        String url = "/api/v1/media/media/" + asset + "/c.webp";
        assertThat(owned("", asset, w.other, MediaAssetType.IMAGE, MediaStatus.READY, false).canonicalCover(url, w.author, null)).as("someone else's").isEmpty();
        assertThat(owned("", asset, w.author, MediaAssetType.IMAGE, MediaStatus.PROCESSING, false).canonicalCover(url, w.author, null)).as("not approved yet").isEmpty();
        assertThat(owned("", asset, w.author, MediaAssetType.VIDEO, MediaStatus.READY, false).canonicalCover(url, w.author, null)).as("a video").isEmpty();
        assertThat(owned("", asset, w.author, MediaAssetType.IMAGE, MediaStatus.READY, true).canonicalCover(url, w.author, null)).as("held by moderation").isEmpty();
        assertThat(owned("", asset, w.author, MediaAssetType.IMAGE, MediaStatus.READY, false).canonicalCover(url, w.author, null)).isPresent();
    }

    @Test
    void thePostCoverEditStoresTheCanonicalPathAndRegistersTheFileForTheDeleteForeverCleanup() {
        PostByIdEntity reel = w.add("REEL", "PUBLISHED", "a reel");
        reel.setMediaUrls(List.of("/api/v1/media/v/1.mp4")); reel.setMediaTypes(List.of("VIDEO"));
        UUID asset = UUID.randomUUID();
        String canonical = "/api/v1/media/media/" + asset + "/c.webp";
        when(w.ownedAssets.canonicalCover(eq("https://cdn.nibras.example/api/v1/media/media/" + asset + "/c.webp"), eq(w.author), any()))
                .thenReturn(Optional.of(canonical));
        ReflectionTestUtils.setField(w.service, "coverRefs", coverRefs);
        w.service.applyEdit(reel.getId(), w.author, new CassandraPostService.EditPostCommand(null, null, null, null, null, null, null, null, null,
                "https://cdn.nibras.example/api/v1/media/media/" + asset + "/c.webp", null));
        assertThat(w.row(reel.getId()).getThumbnailUrl()).isEqualTo(canonical);
        verify(coverRefs).register(reel.getId(), asset);
        assertThatThrownBy(() -> w.service.applyEdit(reel.getId(), w.author, new CassandraPostService.EditPostCommand(null, null, null, null, null,
                null, null, null, null, "https://evil.example/api/v1/media/media/" + asset + "/c.webp", null)))
                .isInstanceOfSatisfying(BadRequestException.class, e -> assertThat(e.getErrorCode()).isEqualTo("COVER_INVALID"));
    }

    // ── M3: the custom cover file goes with "Delete forever" (and only then, and only when nobody else uses it) ──

    @Test
    void deleteForeverRemovesAnExclusiveCustomCoverFile() {
        PostByIdEntity p = deleted("with cover");
        UUID cover = UUID.randomUUID();
        when(coverRefs.of(p.getId())).thenReturn(List.of(cover));
        when(coverRefs.exclusiveTo(p.getId(), cover)).thenReturn(true);
        purge.purge(p.getId(), true);
        verify(ingest).deleteAsset(cover);
        verify(coverRefs).clear(p.getId());
    }

    @Test
    void aCoverAnotherPostStillUsesOrThatIsOneOfThePostsPhotosIsKept() {
        PostByIdEntity p = deleted("with cover");
        UUID shared = UUID.randomUUID(), photo = UUID.randomUUID();
        p.setMediaIds(List.of(photo.toString())); p.setMediaUrls(List.of("/api/v1/media/media/" + photo + "/1.webp"));
        when(coverRefs.of(p.getId())).thenReturn(List.of(shared, photo));
        when(coverRefs.exclusiveTo(p.getId(), shared)).thenReturn(false);
        when(coverRefs.exclusiveTo(p.getId(), photo)).thenReturn(true);
        purge.purge(p.getId(), true);
        verify(ingest, never()).deleteAsset(shared);
        verify(ingest, times(1)).deleteAsset(photo);                                       // as one of the post's own photos only
    }

    // ── HIGH 3: a moderator removal of an author-deleted post ─────────────

    private AdminContentService admin(ModerationRecorder rec, AdminAuditor aud) {
        AdminContentService svc = mock(AdminContentService.class, CALLS_REAL_METHODS);
        ReflectionTestUtils.setField(svc, "postByIdRepo", w.byId);
        ReflectionTestUtils.setField(svc, "postLwt", w.lwt);
        ReflectionTestUtils.setField(svc, "moderationRecorder", rec);
        ReflectionTestUtils.setField(svc, "adminAuditor", aud);
        ReflectionTestUtils.setField(svc, "notificationService", mock(ak.dev.nibras.app.user.service.NotificationService.class));
        return svc;
    }

    @Test
    void aTakedownOfAnAuthorDeletedPostMakesItRemovedKeepsItAndTheAuthorCannotRestoreIt() {
        PostByIdEntity p = deleted("abusive words");
        ModerationRecorder rec = mock(ModerationRecorder.class);
        AdminAuditor aud = mock(AdminAuditor.class);
        admin(rec, aud).removePost(p.getId(), "hate speech reported", null);
        PostByIdEntity row = w.row(p.getId());
        assertThat(row.getStatus()).isEqualTo("REMOVED");
        assertThat(row.getStatusBeforeDelete()).isNull();
        assertThat(row.getTextContent()).as("kept as evidence").isEqualTo("abusive words");
        verify(rec).decision(eq("POST"), eq(p.getId().toString()), eq("ADMIN_POST_REMOVE"), eq("hate speech reported"), any(), any());
        verify(aud).record(any(), eq("Post"), eq(p.getId()), eq("ADMIN_POST_REMOVE"), eq("hate speech reported"));
        assertThatThrownBy(() -> w.service.restorePost(p.getId(), w.author)).isInstanceOf(ForbiddenException.class);
        assertThatThrownBy(() -> w.service.deleteForever(p.getId(), w.author)).isInstanceOf(ForbiddenException.class);
        assertThat(w.service.recentlyDeleted(w.author, null, 20).items()).isEmpty();
        // the purge job finds it REMOVED and drops it from the queue instead of emptying it
        assertThat(purge.purge(p.getId(), true)).isEqualTo(PostPurgeService.Result.GONE);
        assertThat(w.row(p.getId()).getTextContent()).isEqualTo("abusive words");
    }

    @Test
    void aTakedownOfAPostAlreadyBeingPurgedChangesNothing() {
        PostByIdEntity p = deleted("half gone");
        p.setStatusBeforeDelete(null);
        ModerationRecorder rec = mock(ModerationRecorder.class);
        admin(rec, mock(AdminAuditor.class)).removePost(p.getId(), "hate speech reported", null);
        assertThat(w.row(p.getId()).getStatus()).isEqualTo("DELETED");
        verifyNoInteractions(rec);
    }

    @Test
    void aModeratorRestoreNeverBringsBackAPostItsAuthorDeleted() {
        PostByIdEntity p = deleted("abusive words");
        AdminContentService svc = admin(mock(ModerationRecorder.class), mock(AdminAuditor.class));
        svc.removePost(p.getId(), "hate speech reported", null);
        assertThatThrownBy(() -> svc.restorePost(p.getId()))
                .isInstanceOfSatisfying(BadRequestException.class, e -> assertThat(e.getErrorCode()).isEqualTo("POST_AUTHOR_DELETED"));
        assertThat(w.row(p.getId()).getStatus()).isEqualTo("REMOVED");
    }

    // ── M1: a refused combined edit changes nothing ───────────────────────

    PostHydrator hydrator = mock(PostHydrator.class);
    PostLayoutService layouts = mock(PostLayoutService.class);
    PostSettingsService settings = mock(PostSettingsService.class);
    AtomicLong counter = new AtomicLong();
    StringRedisTemplate redis = mock(StringRedisTemplate.class);
    RateLimiter limiter;

    @SuppressWarnings("unchecked")
    private PostActionsService actions() {
        ValueOperations<String, String> ops = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(ops);
        when(ops.increment(any(String.class))).thenAnswer(i -> counter.incrementAndGet());
        when(settings.get(any())).thenReturn(PostSettingsService.Settings.DEFAULT);
        when(hydrator.hydrate(any(PostByIdEntity.class))).thenAnswer(i -> {
            PostByIdEntity p = i.getArgument(0);
            return PostResponse.unavailable(p.getId(), p.getPostType(), null).withActions(p.getEditedAt(), p.getVersion(), true);
        });
        limiter = spy(new RateLimiter(redis));
        return new PostActionsService(w.service, hydrator, limiter, layouts, settings, JSON);
    }

    private JsonNode body(String json) {
        try { return JSON.readTree(json); } catch (Exception e) { throw new IllegalStateException(e); }
    }

    @Test
    void aPhotoRemovalWithAnInvalidLayoutIs400AndTheFileAndTheRowAreUntouched() {
        PostByIdEntity album = w.album("/api/v1/media/media/a/1.webp", "/api/v1/media/media/b/2.webp");
        String firstId = album.getMediaIds().get(0);
        doThrow(new BadRequestException("The layout is not valid.", "LAYOUT_INVALID")).when(layouts).validate(any(), any(), eq(0));
        PostActionsService svc = actions();
        assertThatThrownBy(() -> svc.edit(w.author, album.getId(),
                body("{\"removeMediaId\":\"" + firstId + "\",\"layout\":{\"items\":[{\"position\":9,\"fitMode\":\"FILL\"}]}}"), null))
                .isInstanceOfSatisfying(BadRequestException.class, e -> assertThat(e.getErrorCode()).isEqualTo("LAYOUT_INVALID"));
        assertThat(w.row(album.getId()).getMediaUrls()).hasSize(2);
        assertThat(w.row(album.getId()).getVersion()).isNull();
        verify(w.mediaIngest, never()).deleteAsset(any());
        verifyNoInteractions(w.audit, w.events);
        verify(layouts, never()).edit(any(), any(), any());
    }

    @Test
    void anUnknownPhotoToRemoveIs400BeforeAnythingElseIsWritten() {
        PostByIdEntity album = w.album("/api/v1/media/media/a/1.webp", "/api/v1/media/media/b/2.webp");
        PostActionsService svc = actions();
        assertThatThrownBy(() -> svc.edit(w.author, album.getId(), body("{\"caption\":\"new words\",\"removeMediaId\":\"nope\",\"commentsOff\":true}"), null))
                .isInstanceOfSatisfying(BadRequestException.class, e -> assertThat(e.getErrorCode()).isEqualTo("MEDIA_NOT_FOUND"));
        assertThat(w.row(album.getId()).getTextContent()).isEqualTo("an album");
        verify(settings, never()).apply(any(), any(), anyBoolean(), any(), any(), any());
    }

    @Test
    void theLayoutValidatorChecksPositionsAgainstThePostAsItWillBeAfterTheRemoval() {
        LayoutService ls = mock(LayoutService.class);
        PostLayoutService real = new PostLayoutService(mock(CassandraPostService.class), hydrator, mock(ak.dev.nibras.app.media.service.MediaVariantHydrator.class),
                ls, mock(ak.dev.nibras.app.create.layout.PostLayoutStore.class), new ak.dev.nibras.app.create.CreateProperties());
        PostByIdEntity album = w.album("/api/v1/media/media/a/1.webp", "/api/v1/media/media/b/2.webp");
        var inRange = new PostLayoutService.LayoutPatch(null, null, List.of(new PostLayoutService.ItemPatch(1, "FILL", null, null)));
        var afterRemoval = new PostLayoutService.LayoutPatch(null, null, List.of(new PostLayoutService.ItemPatch(1, "FILL", null, null)));
        real.validate(album, inRange, -1);                                                   // two photos: position 1 exists
        assertThatThrownBy(() -> real.validate(album, afterRemoval, 0))                      // one photo left: position 1 does not
                .isInstanceOfSatisfying(BadRequestException.class, e -> assertThat(e.getErrorCode()).isEqualTo("LAYOUT_INVALID"));
        var badFit = new PostLayoutService.LayoutPatch(null, null, List.of(new PostLayoutService.ItemPatch(0, "WIDE", null, null)));
        assertThatThrownBy(() -> real.validate(album, badFit, -1)).isInstanceOf(BadRequestException.class);
    }

    // ── M2: /layout and /settings obey the same guards as PATCH ───────────

    @Test
    void theSiblingRoutesRefuseAPostInTheModeratorsHandsAndSomeoneElsesPost() {
        PostActionsService svc = actions();
        for (String status : List.of("REMOVED", "PENDING_REVIEW", "REJECTED")) {
            PostByIdEntity p = w.add("EMBEDDED", status, "x");
            p.setMediaUrls(List.of("/api/v1/media/media/a/1.webp"));
            assertThatThrownBy(() -> svc.editLayout(w.author, p.getId(), new PostLayoutService.LayoutPatch("GRID", null, null), null)).as("layout " + status)
                    .isInstanceOf(ForbiddenException.class);
            assertThatThrownBy(() -> svc.editSettings(w.author, p.getId(), true, null, null, null)).as("settings " + status).isInstanceOf(ForbiddenException.class);
        }
        PostByIdEntity mine = w.text("mine");
        assertThatThrownBy(() -> svc.editSettings(w.other, mine.getId(), true, null, null, null)).isInstanceOf(ResourceNotFoundException.class);
        verify(settings, never()).apply(any(), any(), anyBoolean(), any(), any(), any());
        verify(layouts, never()).edit(any(), any(), any());
    }

    @Test
    void aSettingsChangeBumpsTheVersionIsAuditedAndAnUnchangedOneDoesNot() {
        PostByIdEntity p = w.text("mine");
        PostActionsService svc = actions();
        when(settings.apply(any(), any(), anyBoolean(), any(), any(), any())).thenReturn(new PostSettingsService.Settings(true, false, false));
        svc.editSettings(w.author, p.getId(), true, null, null, null);
        assertThat(w.row(p.getId()).getVersion()).isEqualTo(1L);
        assertThat(w.row(p.getId()).getEditedAt()).as("no 'edited' label for a setting").isNull();
        verify(w.audit).record(eq(p.getId()), eq(w.author), eq(PostActionAudit.EDIT), eq(List.of("commentsOff")));
        verify(w.events).updated(eq(p.getId()), eq(w.author), eq(1L));
        // the same value again: nothing is written, versioned or audited
        when(settings.get(p.getId())).thenReturn(new PostSettingsService.Settings(true, false, false));
        svc.editSettings(w.author, p.getId(), true, null, null, null);
        assertThat(w.row(p.getId()).getVersion()).isEqualTo(1L);
        verify(w.audit, times(1)).record(any(), any(), eq(PostActionAudit.EDIT), any());
    }

    @Test
    void aStaleIfMatchOnTheSiblingRoutesIs409() {
        PostByIdEntity p = w.text("mine");
        p.setVersion(4L);
        PostActionsService svc = actions();
        assertThatThrownBy(() -> svc.editSettings(w.author, p.getId(), true, null, null, "\"3\""))
                .isInstanceOfSatisfying(AppException.class, e -> assertThat(e.getErrorCode()).isEqualTo("VERSION_CONFLICT"));
        verify(settings, never()).apply(any(), any(), anyBoolean(), any(), any(), any());
    }

    @Test
    void theSiblingRoutesAreRateLimitedInTheEditBucket() {
        PostByIdEntity p = w.text("mine");
        PostActionsService svc = actions();
        svc.editSettings(w.author, p.getId(), true, null, null, null);
        verify(limiter).check(eq("post-edit"), eq(w.author), anyInt(), any());
    }

    @Test
    void aLayoutRouteEditBumpsTheVersionAndIsAudited() {
        PostByIdEntity p = w.album("/api/v1/media/media/a/1.webp");
        PostActionsService svc = actions();
        svc.editLayout(w.author, p.getId(), new PostLayoutService.LayoutPatch("GRID", null, null), null);
        assertThat(w.row(p.getId()).getVersion()).isEqualTo(1L);
        verify(layouts).validate(any(), any(), eq(-1));
        verify(layouts).edit(eq(w.author), eq(p.getId()), any());
        verify(w.audit).record(eq(p.getId()), eq(w.author), eq(PostActionAudit.EDIT), eq(List.of("layout")));
    }

    // ── M4: layout-only and comments-only edits are versioned ─────────────

    @Test
    void aCommentsOnlyEditBumpsTheVersionAndAnUnchangedValueDoesNot() {
        PostByIdEntity p = w.text("mine");
        PostActionsService svc = actions();
        svc.edit(w.author, p.getId(), body("{\"commentsOff\":true}"), null);
        assertThat(w.row(p.getId()).getVersion()).isEqualTo(1L);
        verify(w.events).updated(eq(p.getId()), eq(w.author), eq(1L));
        when(settings.get(p.getId())).thenReturn(new PostSettingsService.Settings(true, false, false));
        svc.edit(w.author, p.getId(), body("{\"commentsOff\":true}"), null);
        assertThat(w.row(p.getId()).getVersion()).as("the same value is a no-op").isEqualTo(1L);
        verify(w.audit, times(1)).record(any(), any(), eq(PostActionAudit.EDIT), any());
    }

    @Test
    void aLayoutOnlyEditBumpsTheVersion() {
        PostByIdEntity p = w.album("/api/v1/media/media/a/1.webp");
        PostActionsService svc = actions();
        svc.edit(w.author, p.getId(), body("{\"layout\":{\"mode\":\"GRID\"}}"), null);
        assertThat(w.row(p.getId()).getVersion()).isEqualTo(1L);
    }

    @Test
    void bumpVersionHonoursIfMatchAndStopsOnADeleteOrATakedown() {
        PostByIdEntity p = w.text("mine");
        p.setVersion(2L);
        assertThatThrownBy(() -> w.service.bumpVersion(p.getId(), 1L)).isInstanceOfSatisfying(AppException.class, e -> assertThat(e.getErrorCode()).isEqualTo("VERSION_CONFLICT"));
        assertThat(w.service.bumpVersion(p.getId(), 2L).getVersion()).isEqualTo(3L);
        w.row(p.getId()).setStatus("DELETED");
        assertThat(w.service.bumpVersion(p.getId(), null)).isNull();
        PostByIdEntity removed = w.add("TEXT", "REMOVED", "x");
        assertThatThrownBy(() -> w.service.bumpVersion(removed.getId(), null)).isInstanceOf(ForbiddenException.class);
    }

    // ── M5: tags / mentions are refused (see PostEditPolicyTest) -- through the service too ──

    @Test
    void aBodyWithTagsOrMentionsIs400AndNothingIsWritten() {
        PostByIdEntity p = w.text("old");
        PostActionsService svc = actions();
        assertThatThrownBy(() -> svc.edit(w.author, p.getId(), body("{\"caption\":\"new #a\",\"tags\":[\"a\"],\"mentions\":[]}"), null))
                .isInstanceOfSatisfying(BadRequestException.class, e -> assertThat(e.getErrorCode()).isEqualTo("FIELD_NOT_EDITABLE"));
        assertThat(w.row(p.getId()).getTextContent()).isEqualTo("old");
    }

    // ── M6: a deleted post always has its purge-queue row ─────────────────

    @Test
    void ifTheQueueRowCannotBeWrittenTheDeleteFailsAndNothingIsHidden() {
        PostByIdEntity p = w.text("keep me");
        doThrow(new IllegalStateException("postgres down")).when(queue).schedule(any(), any(), any());
        assertThatThrownBy(() -> w.service.deletePost(p.getId(), w.author)).isInstanceOf(IllegalStateException.class);
        assertThat(w.row(p.getId()).getStatus()).isEqualTo("PUBLISHED");
    }

    @Test
    void theQueueRowIsWrittenBeforeTheStatusFlips() {
        PostByIdEntity p = w.text("bye");
        doAnswer(i -> { assertThat(w.row(p.getId()).getStatus()).isEqualTo("PUBLISHED"); return null; }).when(queue).schedule(eq(p.getId()), eq(w.author), any());
        w.service.deletePost(p.getId(), w.author);
        verify(queue).schedule(eq(p.getId()), eq(w.author), any());
        assertThat(w.row(p.getId()).getStatus()).isEqualTo("DELETED");
    }

    // ── M7: account erasure purges soft-deleted posts too ─────────────────

    @Test
    void erasureFindsAndPurgesSoftDeletedPostsThatNoLongerAppearOnTheProfile() {
        PostPurgeService purger = mock(PostPurgeService.class);
        UUID a = UUID.randomUUID(), b = UUID.randomUUID();
        when(queue.pendingPostsOf(w.author)).thenReturn(List.of(a, b));
        when(purger.purge(any(), eq(false))).thenReturn(PostPurgeService.Result.PURGED);
        new PostActionsErasureStep(queue, purger, mock(NamedParameterJdbcTemplate.class)).run(w.author);
        verify(purger).purge(a, false);
        verify(purger).purge(b, false);
        assertThat(new PostActionsErasureStep(queue, purger, mock(NamedParameterJdbcTemplate.class)).name()).isEqualTo("post.purge-deleted");
    }

    @Test
    void erasureIsRetriedWhileFilesAreStillBeingRemoved() {
        PostPurgeService purger = mock(PostPurgeService.class);
        when(queue.pendingPostsOf(w.author)).thenReturn(List.of(UUID.randomUUID()));
        when(purger.purge(any(), eq(false))).thenReturn(PostPurgeService.Result.FILES_PENDING);
        assertThatThrownBy(() -> new PostActionsErasureStep(queue, purger, mock(NamedParameterJdbcTemplate.class)).run(w.author)).isInstanceOf(IllegalStateException.class);
    }

    // ── M8: delete, restore and delete-forever have their own rate-limit buckets ──

    @Test
    void deleteRestoreAndForeverEachUseTheirOwnBucket() {
        PostByIdEntity p = w.text("x");
        PostActionsService svc = actions();
        svc.delete(w.author, p.getId());
        svc.restore(w.author, p.getId());
        svc.delete(w.author, p.getId());
        svc.deleteForever(w.author, p.getId());
        verify(limiter, times(2)).check(eq("post-delete"), eq(w.author), anyInt(), any());
        verify(limiter).check(eq("post-restore"), eq(w.author), anyInt(), any());
        verify(limiter).check(eq("post-purge"), eq(w.author), anyInt(), any());
    }

    // ── L2: turning comments back on never widens a reel limited to followers ──

    @Test
    @SuppressWarnings("unchecked")
    void commentsBackOnOnlyUndoesAnOffAndNeverOpensAFollowersOnlyReel() {
        NamedParameterJdbcTemplate jdbc = mock(NamedParameterJdbcTemplate.class);
        ReelMetaStore rm = mock(ReelMetaStore.class);
        ObjectProvider<ReelMetaStore> rp = mock(ObjectProvider.class);
        when(rp.getIfAvailable()).thenReturn(rm);
        PostSettingsService svc = new PostSettingsService(jdbc, rp, mock(ObjectProvider.class));
        UUID id = UUID.randomUUID();
        var followersOnly = mock(ReelMetaStore.Meta.class);
        when(followersOnly.commentsOff()).thenReturn(false);
        when(rm.bulk(any())).thenReturn(java.util.Map.of(id, followersOnly));
        svc.apply(id, w.author, true, false, null, null);
        verify(rm).updateSettings(eq(id), eq(w.author), any(), any(), eq((String) null), any(), any(), any(), any());
        var off = mock(ReelMetaStore.Meta.class);
        when(off.commentsOff()).thenReturn(true);
        when(rm.bulk(any())).thenReturn(java.util.Map.of(id, off));
        svc.apply(id, w.author, true, false, null, null);
        verify(rm).updateSettings(eq(id), eq(w.author), any(), any(), eq("EVERYONE"), any(), any(), any(), any());
    }

    // ── L4: a delete that lands right after an edit's write: no tag rows or feed row come back ──

    @Test
    void anEditWhoseWriteWasFollowedByADeleteDoesNotReAddTheTagsOrTheFeedRow() {
        PostByIdEntity p = w.text("old");
        w.afterNextWrite = stored -> stored.setStatus("DELETED");
        w.service.applyEdit(p.getId(), w.author, w.text("new words #tag", null));
        verify(w.hashtags, never()).reindexEntitiesForPost(any(), any(), any(), any(), any(), any(), any());
        verify(w.byAuthor, never()).save(any());
    }
}
