package ak.dev.nibras.app.feed.reels.viewer;

import ak.dev.nibras.app.chat.service.MessageService;
import ak.dev.nibras.app.common.cache.RateLimiter;
import ak.dev.nibras.app.common.service.FollowingIdsCache;
import ak.dev.nibras.app.feed.FeedActions;
import ak.dev.nibras.app.feed.api.FeedDtos.FeedbackRequest;
import ak.dev.nibras.app.feed.ranking.CommentOrdering;
import ak.dev.nibras.app.feed.reels.ReelDtos.*;
import ak.dev.nibras.app.feed.reels.ReelEngineService;
import ak.dev.nibras.app.feed.reels.viewer.ReelViewerDtos.*;
import ak.dev.nibras.app.feed.social.FeedSignals;
import ak.dev.nibras.app.post.cassandra.entity.PostByIdEntity;
import ak.dev.nibras.app.post.cassandra.entity.ReelsByDayEntity;
import ak.dev.nibras.app.post.cassandra.repository.CommentByPostRepository;
import ak.dev.nibras.app.post.cassandra.repository.CommentLookupRepository;
import ak.dev.nibras.app.post.cassandra.repository.PostByAuthorRepository;
import ak.dev.nibras.app.post.cassandra.repository.PostCounterRepository;
import ak.dev.nibras.app.post.cassandra.repository.ReelsByDayRepository;
import ak.dev.nibras.app.post.cassandra.service.*;
import ak.dev.nibras.app.settings.safety.entity.Report;
import ak.dev.nibras.app.settings.safety.enums.ReportReason;
import ak.dev.nibras.app.settings.safety.enums.ReportTargetType;
import ak.dev.nibras.app.settings.safety.service.ReportService;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * The Reels "More" menu — server rules for the actions that were silent or missing (docs/feed/REELS_MORE_MENU.md):
 * report (visible-first, filed, hidden for the reporter), not-interested (scope validation, never a fake success),
 * the report-reasons list, and the Latest feed's day-bucket walk.
 */
@SuppressWarnings("unchecked")
class ReelMoreMenuTest {

    final UUID viewer = UUID.randomUUID();
    final UUID creator = UUID.randomUUID();
    final UUID reel = UUID.randomUUID();

    ReelEngineService engine = mock(ReelEngineService.class);
    FeedActions feedActions = mock(FeedActions.class);
    ReportService reportService = mock(ReportService.class);
    ObjectProvider<FeedActions> faProvider = mock(ObjectProvider.class);
    ObjectProvider<ReportService> rsProvider = mock(ObjectProvider.class);
    ReelViewerService svc;

    @BeforeEach
    void setUp() {
        ObjectProvider<MessageService> mp = mock(ObjectProvider.class);
        when(faProvider.getIfAvailable()).thenReturn(feedActions);
        when(rsProvider.getIfAvailable()).thenReturn(reportService);
        CassandraPostService posts = mock(CassandraPostService.class);
        PostByIdEntity p = new PostByIdEntity();
        p.setId(reel); p.setAuthorId(creator); p.setPostType("REEL"); p.setStatus("PUBLISHED");
        when(posts.getById(reel)).thenReturn(p);
        svc = new ReelViewerService(engine, mock(ReelMetaStore.class), new ReelViewerProperties(),
                mock(CassandraReactionService.class), mock(CassandraSaveService.class), mock(CassandraShareService.class),
                mock(CassandraCommentService.class), posts, mock(CommentOrdering.class), mock(CommentByPostRepository.class),
                mock(CommentLookupRepository.class), mock(PostCounterRepository.class), mock(ak.dev.nibras.app.post.cassandra.service.PostHydrator.class),
                mock(FeedSignals.class), faProvider, mp, mock(RateLimiter.class), mock(StringRedisTemplate.class),
                new ObjectMapper().registerModule(new JavaTimeModule()), mock(NamedParameterJdbcTemplate.class));
        svc.setReportService(rsProvider);
    }

    private void visible() {
        ReelCard c = new ReelCard(reel, new Creator(creator, "C", null, false), new Video(null, null, 0, null),
                List.of(), null, "t", new Counts(0, 0, 0), false, false, null, List.of(), Instant.now());
        when(engine.single(any(), eq(reel))).thenReturn(Optional.of(c));
    }

    private Report savedReport() {
        Report r = new Report();
        r.setId(UUID.randomUUID());
        return r;
    }

    // ── Report ──────────────────────────────────────────────────────────────

    @Test
    void reportingAHiddenReelIsReelUnavailableAndFilesNothing() {
        when(engine.single(any(), eq(reel))).thenReturn(Optional.empty());
        assertThatThrownBy(() -> svc.report(viewer, reel, new ReportRequest("SPAM", null)))
                .hasFieldOrPropertyWithValue("errorCode", "REEL_UNAVAILABLE");
        verifyNoInteractions(reportService);
    }

    @Test
    void youCannotReportYourOwnReel() {
        visible();
        assertThatThrownBy(() -> svc.report(creator, reel, new ReportRequest("SPAM", null)))
                .hasFieldOrPropertyWithValue("errorCode", "REPORT_OWN_REEL");
        verifyNoInteractions(reportService);
    }

    @Test
    void anUnknownOrMissingReasonIsA400() {
        visible();
        for (ReportRequest bad : new ReportRequest[]{new ReportRequest("NOPE", null), new ReportRequest(null, null), null}) {
            assertThatThrownBy(() -> svc.report(viewer, reel, bad))
                    .hasFieldOrPropertyWithValue("errorCode", "REPORT_REASON_INVALID");
        }
        verifyNoInteractions(reportService);
    }

    @Test
    void aReportIsFiledAsAPostReportAndTheReelIsHiddenForTheReporter() {
        visible();
        Report filed = savedReport();
        when(reportService.submit(eq(viewer), eq(ReportTargetType.POST), eq(reel), isNull(), eq(ReportReason.HARASSMENT), eq("rude")))
                .thenReturn(filed);
        ReportResult res = svc.report(viewer, reel, new ReportRequest(" harassment ", "rude"));   // trimmed, case-insensitive
        assertThat(res.reportId()).isEqualTo(filed.getId().toString());
        assertThat(res.reason()).isEqualTo("HARASSMENT");
        assertThat(res.hidden()).isTrue();
        assertThat(res.canBlock()).isTrue();
        assertThat(res.creatorId()).isEqualTo(creator.toString());
        // the reporter's own feeds drop it at once: a REPORT feedback is a "hard" hide in the eligibility gate
        verify(feedActions).feedback(eq(viewer), argThat((FeedbackRequest f) ->
                f.postId().equals(reel.toString()) && "REPORT".equals(f.kind()) && "POST".equals(f.scope())));
    }

    @Test
    void aReportStillSucceedsWhenTheHideStepFails() {
        visible();
        when(reportService.submit(any(), any(), any(), any(), any(), any())).thenReturn(savedReport());
        when(feedActions.feedback(any(), any())).thenThrow(new IllegalStateException("redis down"));
        ReportResult res = svc.report(viewer, reel, new ReportRequest("SPAM", null));
        assertThat(res.hidden()).isFalse();            // honest: the report is filed, the instant hide is not guaranteed
        assertThat(res.reportId()).isNotBlank();
    }

    @Test
    void reportingIsA503NotASilentNoOpWhenTheSafetyServiceIsMissing() {
        visible();
        when(rsProvider.getIfAvailable()).thenReturn(null);
        assertThatThrownBy(() -> svc.report(viewer, reel, new ReportRequest("SPAM", null)))
                .hasFieldOrPropertyWithValue("errorCode", "REPORT_UNAVAILABLE");
    }

    @Test
    void theReasonsListCoversEveryReportReasonWithAnI18nKey() {
        List<ReportReasonDto> reasons = svc.reportReasons();
        assertThat(reasons).extracting(ReportReasonDto::code)
                .containsExactlyElementsOf(Arrays.stream(ReportReason.values()).map(Enum::name).toList());
        assertThat(reasons).allSatisfy(r -> assertThat(r.i18nKey()).isEqualTo("report.reason." + r.code().toLowerCase(Locale.ROOT)));
    }

    // ── Not interested / hide this creator ──────────────────────────────────

    @Test
    void notInterestedInTheReelIsPostScopedAndReturnsTheUndoId() {
        visible();
        when(feedActions.feedback(any(), any())).thenReturn(Map.of("feedbackId", "fb-1"));
        NotInterestedResult r = svc.notInterested(viewer, reel, new NotInterestedRequest("reel"));
        assertThat(r.scope()).isEqualTo("REEL");
        assertThat(r.feedbackId()).isEqualTo("fb-1");
        verify(feedActions).feedback(eq(viewer), argThat((FeedbackRequest f) ->
                "NOT_INTERESTED".equals(f.kind()) && "POST".equals(f.scope()) && f.postId().equals(reel.toString())));
    }

    @Test
    void hideThisCreatorIsAuthorScoped() {
        visible();
        when(feedActions.feedback(any(), any())).thenReturn(Map.of("feedbackId", "fb-2"));
        NotInterestedResult r = svc.notInterested(viewer, reel, new NotInterestedRequest("CREATOR"));
        assertThat(r.scope()).isEqualTo("CREATOR");
        verify(feedActions).feedback(eq(viewer), argThat((FeedbackRequest f) -> "AUTHOR".equals(f.scope())));
    }

    @Test
    void notInterestedRefusesBadScopesOwnReelsAndAMissingFeedbackService() {
        visible();
        assertThatThrownBy(() -> svc.notInterested(viewer, reel, new NotInterestedRequest("EVERYTHING")))
                .hasFieldOrPropertyWithValue("errorCode", "NOT_INTERESTED_SCOPE_INVALID");
        assertThatThrownBy(() -> svc.notInterested(creator, reel, new NotInterestedRequest("CREATOR")))
                .hasFieldOrPropertyWithValue("errorCode", "NOT_INTERESTED_OWN_REEL");
        when(faProvider.getIfAvailable()).thenReturn(null);
        assertThatThrownBy(() -> svc.notInterested(viewer, reel, null))
                .hasFieldOrPropertyWithValue("errorCode", "FEEDBACK_UNAVAILABLE");      // never a fake 200
        verifyNoInteractions(feedActions);
    }

    @Test
    void notInterestedOnAHiddenReelIsReelUnavailable() {
        when(engine.single(any(), eq(reel))).thenReturn(Optional.empty());
        assertThatThrownBy(() -> svc.notInterested(viewer, reel, null))
                .hasFieldOrPropertyWithValue("errorCode", "REEL_UNAVAILABLE");
    }

    // ── Latest feed: the day-bucket walk ────────────────────────────────────

    private ReelFeedService feed(ReelsByDayRepository repo) {
        return new ReelFeedService(mock(PostByAuthorRepository.class), repo, mock(PostCounterRepository.class),
                mock(FollowingIdsCache.class), mock(ThreadPoolTaskExecutor.class));
    }

    private ReelsByDayEntity row(Instant at) {
        ReelsByDayEntity e = new ReelsByDayEntity();
        e.setPostId(UUID.randomUUID());
        e.setCreatedAt(at);
        return e;
    }

    @Test
    void latestWalksBackwardsAcrossEmptyDaysUntilThePageIsFull() {
        ReelsByDayRepository repo = mock(ReelsByDayRepository.class);
        LocalDate today = LocalDate.now(ZoneOffset.UTC);
        Instant older = today.minusDays(2).atStartOfDay().toInstant(ZoneOffset.UTC).plusSeconds(60);
        when(repo.firstPage(eq(today.toString()), anyInt())).thenReturn(List.of());
        when(repo.firstPage(eq(today.minusDays(1).toString()), anyInt())).thenReturn(List.of());
        when(repo.firstPage(eq(today.minusDays(2).toString()), anyInt())).thenReturn(List.of(row(older)));
        List<ReelsByDayEntity> out = feed(repo).latestReels(null, 5);
        assertThat(out).hasSize(1);
        verify(repo).firstPage(eq(today.toString()), eq(5));
        verify(repo).firstPage(today.minusDays(2).toString(), 5);        // asks for what is still missing (5 - 0)
    }

    @Test
    void latestUsesTheCursorInsideItsOwnDayThenFirstPagesOfEarlierDays() {
        ReelsByDayRepository repo = mock(ReelsByDayRepository.class);
        Instant cursor = Instant.parse("2026-12-18T10:00:00Z");
        when(repo.nextPage(eq("2026-12-18"), eq(cursor), anyInt())).thenReturn(List.of(row(cursor.minusSeconds(60))));
        when(repo.firstPage(eq("2026-12-17"), anyInt())).thenReturn(List.of(row(cursor.minusSeconds(86_400))));
        List<ReelsByDayEntity> out = feed(repo).latestReels(cursor, 2);
        assertThat(out).hasSize(2);
        verify(repo).nextPage("2026-12-18", cursor, 2);
        verify(repo).firstPage("2026-12-17", 1);
        verify(repo, never()).firstPage(eq("2026-12-18"), anyInt());     // the cursor's day never restarts from the top
    }

    @Test
    void latestStopsAtItsLookBackLimit() {
        ReelsByDayRepository repo = mock(ReelsByDayRepository.class);
        when(repo.firstPage(anyString(), anyInt())).thenReturn(List.of());
        assertThat(feed(repo).latestReels(null, 10)).isEmpty();
        verify(repo, times(30)).firstPage(anyString(), anyInt());
    }
}
