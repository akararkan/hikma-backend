package ak.dev.nibras.app.media.video;

import ak.dev.nibras.app.media.video.VideoModel.Lane;
import ak.dev.nibras.app.media.video.VideoModel.Status;
import ak.dev.nibras.app.post.cassandra.entity.PostByIdEntity;
import ak.dev.nibras.app.post.cassandra.repository.PostByIdRepository;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.*;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.DefaultTransactionDefinition;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/**
 * Post / Reel views → video view counter → automatic, idempotent AV1 promotion scheduling.
 * Part 1 runs the store SQL against the LOCAL database inside one always-rolled-back transaction (skipped without it).
 * Part 2 is the relay and the scheduling logic with mocks.
 */
class VideoPromotionTest {

    // ── part 1: the SQL ──────────────────────────────────────────────────────

    @Nested
    class Sql {
        DataSourceTransactionManager tm;
        TransactionStatus tx;
        VideoStore store;
        NamedParameterJdbcTemplate jdbc;

        @BeforeEach
        void open() {
            try {
                DriverManagerDataSource ds = new DriverManagerDataSource(
                        System.getenv().getOrDefault("TEST_DB_URL", "jdbc:postgresql://localhost:5432/irc"),
                        System.getenv().getOrDefault("DB_USERNAME", "khi"), System.getenv().getOrDefault("DB_PASSWORD", ""));
                ds.getConnection().close();
                tm = new DataSourceTransactionManager(ds);
                jdbc = new NamedParameterJdbcTemplate(ds);
                Integer n = jdbc.getJdbcTemplate().queryForObject("SELECT count(*) FROM information_schema.tables WHERE table_name IN ('media_videos','media_video_jobs','media_video_renditions')", Integer.class);
                Assumptions.assumeTrue(n != null && n == 3, "migration 011 not applied in this database");
                tx = tm.getTransaction(new DefaultTransactionDefinition());
                store = new VideoStore(jdbc);
            } catch (java.sql.SQLException | org.springframework.jdbc.CannotGetJdbcConnectionException e) {
                Assumptions.abort("no local database: " + e.getMessage());
            }
        }

        @AfterEach
        void rollback() { if (tx != null) tm.rollback(tx); }

        private UUID ready(int views) {
            UUID id = UUID.randomUUID();
            store.create(id, null, UUID.randomUUID(), "POST", "POST_MEDIA", "UPLOAD", "originals/x", null, 100L, 100L, "video/mp4", 1, "cfg", Status.UPLOADED);
            jdbc.getJdbcTemplate().update("UPDATE media_videos SET status = 'READY', view_count = ? WHERE id = ?", views, id);
            return id;
        }

        @Test @DisplayName("addViewReturning returns the new count for a pipeline video and empty for anything else")
        void counts() {
            UUID id = ready(0);
            assertThat(store.addViewReturning(id)).hasValue(1);
            assertThat(store.addViewReturning(id)).hasValue(2);
            assertThat(store.addViewReturning(UUID.randomUUID())).isEmpty();      // an image, an old video: not in the pipeline
        }

        @Test @DisplayName("promotionEligible: READY, at/above the threshold, no AV1, no promotion job yet — and only that video")
        void eligibility() {
            UUID hot = ready(1000), cold = ready(999);
            assertThat(store.promotionEligible(hot, 1000)).isPresent();
            assertThat(store.promotionEligible(cold, 1000)).isEmpty();
            // not READY → not eligible
            jdbc.getJdbcTemplate().update("UPDATE media_videos SET status = 'PARTIAL' WHERE id = ?", hot);
            assertThat(store.promotionEligible(hot, 1000)).isEmpty();
            jdbc.getJdbcTemplate().update("UPDATE media_videos SET status = 'READY' WHERE id = ?", hot);
            // a job row exists → someone already scheduled it
            VideoRow row = store.find(hot).orElseThrow();
            assertThat(store.ensureJobFresh(hot, Lane.PROMOTION, row.processingVersion(), row.configHash())).isTrue();
            assertThat(store.promotionEligible(hot, 1000)).isEmpty();
        }

        @Test @DisplayName("ensureJobFresh is atomic: exactly one of two racing callers creates the job")
        void atomic() {
            UUID id = ready(5);
            VideoRow row = store.find(id).orElseThrow();
            assertThat(store.ensureJobFresh(id, Lane.PROMOTION, row.processingVersion(), row.configHash())).isTrue();
            assertThat(store.ensureJobFresh(id, Lane.PROMOTION, row.processingVersion(), row.configHash())).isFalse();
            assertThat(store.jobState(id, Lane.PROMOTION, row.processingVersion(), row.configHash())).hasValue("QUEUED");
        }

        @Test @DisplayName("the sweeper query and the single-video query agree")
        void sweeperAgrees() {
            UUID hot = ready(5000);
            assertThat(store.promotionCandidates(1000, 500).stream().map(VideoRow::id)).contains(hot);
            assertThat(store.promotionEligible(hot, 1000)).isPresent();
        }
    }

    // ── part 2: relay + scheduling ───────────────────────────────────────────

    private final VideoStore store = mock(VideoStore.class);
    private final VideoJobPublisher publisher = mock(VideoJobPublisher.class);
    private VideoProperties props;
    private VideoService service;

    @BeforeEach
    void wire() {
        props = VideoProperties.defaults();
        props.setMode("ACTIVE");
        props.getPromotion().setEnabled(true);
        props.getPromotion().setAv1ViewThreshold(1000);
        service = new VideoService(props, store, publisher, null, null, null, null, null, new SimpleMeterRegistry());
    }

    private static VideoRow row(UUID id, long views) {
        return new VideoRow(id, id, UUID.randomUUID(), "POST", "POST_MEDIA", "UPLOAD", "k", null, 1L, 1L, "video/mp4", null, null, null, null,
                Status.READY, 1, "cfg", null, null, 0, 100, null, false, null, null, null, views, null, null, null);
    }

    @Test @DisplayName("the view that crosses the threshold schedules the AV1 promotion — once")
    void crossingSchedules() {
        UUID id = UUID.randomUUID();
        when(store.addViewReturning(id)).thenReturn(java.util.OptionalLong.of(1000));
        when(store.promotionEligible(id, 1000)).thenReturn(Optional.of(row(id, 1000)));
        when(store.ensureJobFresh(eq(id), eq(Lane.PROMOTION), eq(1), eq("cfg"))).thenReturn(true);
        service.recordView(id);
        verify(publisher, times(1)).publish(any(VideoRow.class), eq(Lane.PROMOTION), eq(0));
    }

    @Test @DisplayName("a lost race (job row already there) publishes nothing")
    void lostRacePublishesNothing() {
        UUID id = UUID.randomUUID();
        when(store.addViewReturning(id)).thenReturn(java.util.OptionalLong.of(1001));
        when(store.promotionEligible(id, 1000)).thenReturn(Optional.of(row(id, 1001)));
        when(store.ensureJobFresh(any(), any(), anyInt(), any())).thenReturn(false);
        service.recordView(id);
        verify(publisher, never()).publish(any(), any(), anyInt());
    }

    @Test @DisplayName("below the threshold, with promotion off, or in mode OFF: the view is counted, nothing is scheduled")
    void gates() {
        UUID id = UUID.randomUUID();
        when(store.addViewReturning(id)).thenReturn(java.util.OptionalLong.of(10));
        service.recordView(id);
        verify(store, never()).promotionEligible(any(), anyLong());

        when(store.addViewReturning(id)).thenReturn(java.util.OptionalLong.of(5000));
        props.getPromotion().setEnabled(false);
        service.recordView(id);
        props.getPromotion().setEnabled(true);
        props.setMode("OFF");
        service.recordView(id);
        verify(store, never()).promotionEligible(any(), anyLong());
        verify(publisher, never()).publish(any(), any(), anyInt());
    }

    @Test @DisplayName("a view of something that is not a pipeline video does nothing")
    void notAPipelineVideo() {
        UUID id = UUID.randomUUID();
        when(store.addViewReturning(id)).thenReturn(java.util.OptionalLong.empty());
        service.recordView(id);
        verify(store, never()).promotionEligible(any(), anyLong());
    }

    // ── the relay: post / Reel view → video ids ──────────────────────────────

    private VideoViewRelay relay(PostByIdEntity post, boolean firstViewForUser) {
        PostByIdRepository posts = mock(PostByIdRepository.class);
        when(posts.findById(any())).thenReturn(Optional.ofNullable(post));
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        @SuppressWarnings("unchecked") ValueOperations<String, String> ops = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(ops);
        when(ops.setIfAbsent(anyString(), anyString(), any(Duration.class))).thenReturn(firstViewForUser);
        return new VideoViewRelay(props, posts, service, redis);
    }

    private static PostByIdEntity post(UUID video, UUID image) {
        PostByIdEntity p = new PostByIdEntity();
        p.setMediaIds(List.of(image.toString(), video.toString(), "not-a-uuid"));
        p.setMediaTypes(List.of("IMAGE", "VIDEO", "VIDEO"));
        return p;
    }

    @Test @DisplayName("a first view of a post counts each VIDEO it carries — not its images, not malformed ids")
    void relayBumpsVideosOnly() {
        UUID video = UUID.randomUUID(), image = UUID.randomUUID(), viewer = UUID.randomUUID();
        when(store.addViewReturning(any())).thenReturn(java.util.OptionalLong.empty());
        relay(post(video, image), true).onPostViewed(UUID.randomUUID(), viewer);
        verify(store, times(1)).addViewReturning(video);
        verify(store, never()).addViewReturning(image);
    }

    @Test @DisplayName("the same viewer again (post view then Reel view): counted once")
    void relayDedupes() {
        UUID video = UUID.randomUUID();
        relay(post(video, UUID.randomUUID()), false).onPostViewed(UUID.randomUUID(), UUID.randomUUID());
        verify(store, never()).addViewReturning(any());
    }

    @Test @DisplayName("mode OFF reads nothing; a failure inside the relay never escapes (a view must not fail)")
    void relayIsSafe() {
        UUID video = UUID.randomUUID();
        props.setMode("OFF");
        PostByIdRepository posts = mock(PostByIdRepository.class);
        new VideoViewRelay(props, posts, service, mock(StringRedisTemplate.class)).onPostViewed(UUID.randomUUID(), UUID.randomUUID());
        verifyNoInteractions(posts);

        props.setMode("ACTIVE");
        PostByIdRepository broken = mock(PostByIdRepository.class);
        when(broken.findById(any())).thenThrow(new RuntimeException("cassandra down"));
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        @SuppressWarnings("unchecked") ValueOperations<String, String> ops = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(ops);
        when(ops.setIfAbsent(anyString(), anyString(), any(Duration.class))).thenReturn(true);
        new VideoViewRelay(props, broken, service, redis).onPostViewed(UUID.randomUUID(), UUID.randomUUID());   // must not throw
    }
}
