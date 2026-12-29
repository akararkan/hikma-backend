package ak.dev.nibras.app.post.actions;

import ak.dev.nibras.app.admin.ops.JobPauseRegistry;
import ak.dev.nibras.app.admin.ops.JobRunRecorder;
import ak.dev.nibras.app.media.service.MediaIngestService;
import ak.dev.nibras.app.post.cassandra.entity.CommentByPostEntity;
import ak.dev.nibras.app.post.cassandra.entity.PostByIdEntity;
import ak.dev.nibras.app.post.cassandra.repository.*;
import ak.dev.nibras.app.settings.safety.repository.ReportRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/** The purge routine and its daily job, on a fake clock: rows then files, retried, idempotent, held while a report is open. */
class PostPurgeTest {

    final Instant day0 = Instant.parse("2026-12-01T04:00:00Z");
    PostWorld w;
    PostPurgeService purge;
    PostPurgeQueue queue = mock(PostPurgeQueue.class);
    CommentByPostRepository comments = mock(CommentByPostRepository.class);
    ReactionByPostRepository reactions = mock(ReactionByPostRepository.class);
    SaveLookupRepository saves = mock(SaveLookupRepository.class);
    PostCounterRepository counters = mock(PostCounterRepository.class);
    MediaByPostRepository albums = mock(MediaByPostRepository.class);
    MediaIngestService ingest = mock(MediaIngestService.class);
    MediaPurger cdn = mock(MediaPurger.class);
    PostActionAudit audit = mock(PostActionAudit.class);
    ReportRepository reports = mock(ReportRepository.class);
    DeletedPostByAuthorRepository trash = mock(DeletedPostByAuthorRepository.class);
    PostLwt lwt;
    ThreadPoolTaskExecutor executor = mock(ThreadPoolTaskExecutor.class);
    PostByIdEntity post;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void wire() {
        w = new PostWorld();
        lwt = w.lwt;
        purge = mock(PostPurgeService.class, CALLS_REAL_METHODS);
        ObjectProvider<ak.dev.nibras.app.feed.reels.viewer.ReelMetaStore> provider = mock(ObjectProvider.class);
        set("postByIdRepo", w.byId); set("commentByPostRepo", comments); set("commentReactionRepo", mock(CommentReactionRepository.class));
        set("commentCounterRepo", mock(CommentCounterRepository.class)); set("replyByCommentRepo", mock(ReplyByCommentRepository.class));
        set("reactionByPostRepo", reactions); set("saveLookupRepo", saves); set("saveByUserRepo", mock(SaveByUserRepository.class));
        set("viewByPostRepo", mock(ViewByPostRepository.class)); set("shareByPostRepo", mock(ShareByPostRepository.class));
        set("mediaByPostRepo", albums); set("postCounterRepo", counters); set("deletedIndex", trash);
        set("notificationRepo", mock(ak.dev.nibras.app.user.repository.NotificationRepository.class)); set("mediaIngest", ingest); set("queue", queue); set("lwt", lwt);
        set("mediaPurger", cdn); set("audit", audit); set("reports", reports); set("taskExecutor", executor);
        set("jdbc", mock(NamedParameterJdbcTemplate.class)); set("reelMeta", provider);
        post = w.album("/api/v1/media/a/1.webp", "/api/v1/media/a/2.webp");
        post.setStatus("DELETED"); post.setStatusBeforeDelete("PUBLISHED"); post.setDeletedAt(day0); post.setPurgeAfter(day0.plus(Duration.ofDays(30)));
        post.setTextContent("words that must go");
        when(comments.findAllForPost(post.getId())).thenReturn(List.of(CommentByPostEntity.builder().commentId(UUID.randomUUID()).build()));
    }

    private void set(String field, Object v) { ReflectionTestUtils.setField(purge, field, v); }

    // ── the purge itself ──────────────────────────────────────────────────

    @Test
    void purgeRemovesTheChildrenThenEmptiesTheRowThenRemovesTheFiles() {
        assertThat(purge.purge(post.getId(), true)).isEqualTo(PostPurgeService.Result.PURGED);
        verify(comments).deleteAllForPost(post.getId());
        verify(reactions).deleteAllForPost(post.getId());
        verify(saves).deleteAllForPost(post.getId());
        verify(counters).deleteByPostId(post.getId());
        verify(albums).deleteAllFor(post.getId());
        // order: file list saved BEFORE the row is emptied, files removed AFTER
        InOrder order = inOrder(queue, lwt, ingest);
        order.verify(queue).markFilesPending(eq(post.getId()), eq(w.author), anyList());
        order.verify(lwt).scrub(eq(post.getId()), any());
        order.verify(ingest, times(2)).deleteAsset(any());
        PostByIdEntity row = w.row(post.getId());
        assertThat(row.getTextContent()).isNull();
        assertThat(row.getMediaUrls()).isNull();
        assertThat(row.getStatus()).as("a purged post stays DELETED so nothing resurrects it").isEqualTo("DELETED");
        assertThat(row.getStatusBeforeDelete()).as("and cannot be restored").isNull();
        verify(trash).deleteRow(w.author, day0, post.getId());
        verify(cdn).purge(anyList());
        verify(audit).record(post.getId(), null, PostActionAudit.PURGE, List.of());
        verify(queue).done(post.getId());
    }

    @Test
    void aFileThatCannotBeRemovedIsRetriedAndOnlyThatFileIsKept() {
        UUID first = UUID.fromString(post.getMediaIds().get(0));
        doThrow(new IllegalStateException("storage down")).when(ingest).deleteAsset(first);
        assertThat(purge.purge(post.getId(), true)).isEqualTo(PostPurgeService.Result.FILES_PENDING);
        assertThat(w.row(post.getId()).getMediaUrls()).as("the rows are gone even though a file is not").isNull();
        verify(queue).filesRemaining(eq(post.getId()), eq(List.of("a:" + first)));
        verify(queue, never()).done(post.getId());

        // the next job run: storage is back
        reset(ingest);
        var entry = new PostPurgeQueue.Entry(post.getId(), w.author, day0, "FILES_PENDING", false, null, List.of("a:" + first), 1);
        assertThat(purge.retryFiles(entry)).isEqualTo(PostPurgeService.Result.PURGED);
        verify(ingest).deleteAsset(first);
        verify(queue).done(post.getId());
    }

    @Test
    void aCdnFailureKeepsTheWholeListForTheNextRun() {
        doThrow(new IllegalStateException("cdn down")).when(cdn).purge(anyList());
        assertThat(purge.purge(post.getId(), true)).isEqualTo(PostPurgeService.Result.FILES_PENDING);
        verify(queue).filesRemaining(eq(post.getId()), argThat(l -> l.size() == 2));
    }

    @Test
    void purgingTwiceIsHarmless() {
        purge.purge(post.getId(), true);
        reset(ingest, cdn, queue);
        assertThat(purge.purge(post.getId(), true)).isEqualTo(PostPurgeService.Result.PURGED);
        verify(ingest, never()).deleteAsset(any());                    // the row no longer lists any file
        verify(queue).doneUnlessFilesPending(post.getId());
    }

    @Test
    void aPostThatIsNotDeletedIsNeverPurgedByTheJob() {
        PostByIdEntity live = w.text("live and well");
        assertThat(purge.purge(live.getId(), true)).isEqualTo(PostPurgeService.Result.GONE);
        assertThat(w.row(live.getId()).getTextContent()).isEqualTo("live and well");
        verify(queue).cancel(live.getId());
        verifyNoInteractions(comments, ingest);
    }

    @Test
    void anUnknownPostJustLeavesTheQueue() {
        UUID id = UUID.randomUUID();
        assertThat(purge.purge(id, true)).isEqualTo(PostPurgeService.Result.GONE);
        verify(queue).done(id);
    }

    @Test
    void aFailingChildTableDoesNotStrandTheRest() {
        doThrow(new IllegalStateException("cassandra")).when(comments).deleteAllForPost(any());
        assertThat(purge.purge(post.getId(), true)).isEqualTo(PostPurgeService.Result.PURGED);
        verify(reactions).deleteAllForPost(post.getId());
        verify(counters).deleteByPostId(post.getId());
    }

    @Test
    void theLogsOfAPurgeCarryNoText() {
        var out = new ArrayList<String>();
        ch.qos.logback.classic.Logger logger = (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(PostPurgeService.class);
        var appender = new ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>();
        appender.start();
        logger.addAppender(appender);
        try {
            doThrow(new IllegalStateException("words that must go")).when(ingest).deleteAsset(any());
            purge.purge(post.getId(), true);
        } finally { logger.detachAppender(appender); }
        appender.list.forEach(e -> out.add(e.getFormattedMessage() + String.valueOf(e.getThrowableProxy())));
        assertThat(out).isNotEmpty();
        assertThat(String.join("\n", out)).doesNotContain("words that must go");
    }

    // ── delete forever and reports ────────────────────────────────────────

    @Test
    void deleteForeverWithoutAReportPurgesNow() {
        when(reports.hasOpenReport(any(), eq(post.getId()))).thenReturn(false);
        assertThat(purge.deleteForever(post, day0)).isFalse();
        verify(trash).deleteRow(w.author, day0, post.getId());
        verify(queue).schedule(eq(post.getId()), eq(w.author), eq(day0));
        verify(executor).execute(any(Runnable.class));
    }

    @Test
    void deleteForeverWithAnOpenReportKeepsAHiddenCopyForModerators() {
        when(reports.hasOpenReport(any(), eq(post.getId()))).thenReturn(true);
        assertThat(purge.deleteForever(post, day0)).isTrue();
        verify(queue).hold(eq(post.getId()), eq(w.author), eq(day0.plus(Duration.ofDays(30))));
        verify(executor, never()).execute(any());
        assertThat(w.row(post.getId()).getModeratorHold()).isTrue();
        assertThat(w.row(post.getId()).getTextContent()).as("nothing is destroyed").isEqualTo("words that must go");
    }

    @Test
    void ifTheReportCheckFailsTheCopyIsKept() {
        when(reports.hasOpenReport(any(), any())).thenThrow(new IllegalStateException("postgres down"));
        assertThat(purge.hasOpenReport(post.getId())).isTrue();
    }

    // ── the daily job on a fake clock ─────────────────────────────────────

    private PostPurgeJob job() {
        PostPurgeJob j = new PostPurgeJob(queue, purge, mock(JobRunRecorder.class), mock(JobPauseRegistry.class));
        ReflectionTestUtils.setField(j, "batch", 100);
        return j;
    }

    private PostPurgeQueue.Entry due(PostByIdEntity p) {
        return new PostPurgeQueue.Entry(p.getId(), w.author, p.getPurgeAfter(), "PENDING", false, null, List.of(), 0);
    }

    @Test
    void theJobPurgesAPostOnlyOnceItsThirtyDaysAreOver() {
        var e = due(post);
        // day 29: the queue does not return it yet (purge_after is in the future)
        when(queue.due(eq(day0.plus(Duration.ofDays(29))), anyInt())).thenReturn(List.of());
        assertThat(job().runOnce(day0.plus(Duration.ofDays(29))).processed()).isZero();
        assertThat(w.row(post.getId()).getTextContent()).isEqualTo("words that must go");
        // day 31
        when(queue.due(eq(day0.plus(Duration.ofDays(31))), anyInt())).thenReturn(List.of(e)).thenReturn(List.of());
        var stats = job().runOnce(day0.plus(Duration.ofDays(31)));
        assertThat(stats.processed()).isEqualTo(1);
        assertThat(w.row(post.getId()).getTextContent()).isNull();
    }

    @Test
    void aSecondRunFindsNothingLeftToDo() {
        when(queue.due(any(), anyInt())).thenReturn(List.of(due(post))).thenReturn(List.of());
        job().runOnce(day0.plus(Duration.ofDays(31)));
        reset(ingest);
        when(queue.due(any(), anyInt())).thenReturn(List.of());
        assertThat(job().runOnce(day0.plus(Duration.ofDays(32))).processed()).isZero();
        verifyNoInteractions(ingest);
    }

    @Test
    void anOpenReportPostponesThePurgeByThirtyDaysAndAClosedOneReleasesIt() {
        when(queue.due(any(), anyInt())).thenReturn(List.of(due(post))).thenReturn(List.of());
        when(reports.hasOpenReport(any(), eq(post.getId()))).thenReturn(true);
        var stats = job().runOnce(day0.plus(Duration.ofDays(31)));
        assertThat(stats.processed()).isZero();
        assertThat(w.row(post.getId()).getTextContent()).as("kept for the report").isEqualTo("words that must go");
        // the report closes
        when(queue.due(any(), anyInt())).thenReturn(List.of(due(post))).thenReturn(List.of());
        when(reports.hasOpenReport(any(), eq(post.getId()))).thenReturn(false);
        assertThat(job().runOnce(day0.plus(Duration.ofDays(32))).processed()).isEqualTo(1);
    }

    @Test
    void anOpenReportDoesNotKeepAPostPastSixtyDays() {
        when(queue.due(any(), anyInt())).thenReturn(List.of(due(post))).thenReturn(List.of());
        when(reports.hasOpenReport(any(), any())).thenReturn(true);
        assertThat(job().runOnce(day0.plus(Duration.ofDays(61))).processed()).isEqualTo(1);
    }

    @Test
    void oneFailingPostNeverStopsTheOthers() {
        PostByIdEntity other = w.text("second");
        other.setStatus("DELETED"); other.setStatusBeforeDelete("PUBLISHED"); other.setPurgeAfter(day0);
        when(queue.due(any(), anyInt())).thenReturn(List.of(due(post), due(other))).thenReturn(List.of());
        when(w.byId.findById(post.getId())).thenThrow(new IllegalStateException("cassandra down"));
        var stats = job().runOnce(day0.plus(Duration.ofDays(31)));
        assertThat(stats.failed()).isEqualTo(1);
        assertThat(stats.processed()).isEqualTo(1);
    }

    @Test
    void theJobRetriesFilesFromEarlierRunsFirst() {
        UUID asset = UUID.randomUUID();
        when(queue.filesPending(anyInt())).thenReturn(List.of(new PostPurgeQueue.Entry(UUID.randomUUID(), w.author, day0, "FILES_PENDING", false, null, List.of("a:" + asset), 2)));
        when(queue.due(any(), anyInt())).thenReturn(List.of());
        var stats = job().runOnce(day0.plus(Duration.ofDays(40)));
        assertThat(stats.processed()).isEqualTo(1);
        verify(ingest).deleteAsset(asset);
    }

    @Test
    void aPausedJobDoesNothing() {
        JobPauseRegistry pause = mock(JobPauseRegistry.class);
        when(pause.isPaused(PostPurgeJob.JOB)).thenReturn(true);
        PostPurgeJob j = new PostPurgeJob(queue, purge, mock(JobRunRecorder.class), pause);
        j.run();
        verifyNoInteractions(queue);
    }

    private static int anyInt() { return org.mockito.ArgumentMatchers.anyInt(); }
}
