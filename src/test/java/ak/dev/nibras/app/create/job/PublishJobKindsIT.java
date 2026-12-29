package ak.dev.nibras.app.create.job;

import ak.dev.nibras.app.chat.attachments.AttachmentState;
import ak.dev.nibras.app.chat.attachments.ChatAttachment;
import ak.dev.nibras.app.chat.attachments.ChatAttachmentStore;
import ak.dev.nibras.app.common.cache.RateLimiter;
import ak.dev.nibras.app.create.CreateAnalytics;
import ak.dev.nibras.app.create.CreateProperties;
import ak.dev.nibras.app.create.job.PublishJobDtos.*;
import ak.dev.nibras.app.create.job.PublishJobModel.ItemRow;
import ak.dev.nibras.app.create.job.PublishJobModel.Observation;
import ak.dev.nibras.app.create.layout.LayoutService;
import ak.dev.nibras.app.create.layout.PostLayoutStore;
import ak.dev.nibras.app.create.postsettings.PostSettingsService;
import ak.dev.nibras.app.media.entity.MediaAsset;
import ak.dev.nibras.app.media.enums.MediaAssetType;
import ak.dev.nibras.app.media.enums.MediaStatus;
import ak.dev.nibras.app.media.repository.MediaAssetRepository;
import ak.dev.nibras.app.moderation.safety.MediaModerationStore;
import ak.dev.nibras.app.moderation.workflow.PostPublicationGate;
import ak.dev.nibras.app.post.cassandra.entity.HighlightByAuthorEntity;
import ak.dev.nibras.app.post.cassandra.entity.PostByIdEntity;
import ak.dev.nibras.app.post.cassandra.service.CassandraHighlightService;
import ak.dev.nibras.app.post.cassandra.service.CassandraPostService;
import ak.dev.nibras.app.post.cassandra.service.CassandraStoryService;
import ak.dev.nibras.app.post.cassandra.service.PostMediaResolver;
import ak.dev.nibras.app.user.service.UserProfileService;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.DefaultTransactionDefinition;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The job kinds beyond a post, and the crash window, END TO END: the real job service, the real SQL (one transaction that is
 * always rolled back, so nothing persists) and the REAL {@link PublishTargets}; only the Cassandra services, the media pipelines
 * and the moderation store are scripted. Proves what the mocked IT cannot: that an avatar, cover, highlight and chat attachment
 * go from upload to published through the existing services, that moderation holds are respected, and that a retry after a crash
 * between the Cassandra write and the job save creates exactly one post.
 */
class PublishJobKindsIT {

    DataSourceTransactionManager tm;
    TransactionStatus tx;
    NamedParameterJdbcTemplate jdbc;

    PublishJobStore store;
    CreateProperties props;
    ItemObserver observer;
    PublishTargets targets;
    PublishJobService service;
    MediaAssetRepository assets = mock(MediaAssetRepository.class);

    CassandraPostService posts = mock(CassandraPostService.class);
    CassandraStoryService stories = mock(CassandraStoryService.class);
    CassandraHighlightService highlights = mock(CassandraHighlightService.class);
    PostMediaResolver resolver = mock(PostMediaResolver.class);
    PostPublicationGate gate = mock(PostPublicationGate.class);
    UserProfileService profiles = mock(UserProfileService.class);
    ChatAttachmentStore chatStore = mock(ChatAttachmentStore.class);
    MediaModerationStore moderation = mock(MediaModerationStore.class);
    PostSettingsService settings = mock(PostSettingsService.class);
    final List<Runnable> kicked = new ArrayList<>();
    final Map<Integer, Observation> script = new HashMap<>();

    final UUID me = UUID.randomUUID();

    @SuppressWarnings("unchecked")
    private static <T> ObjectProvider<T> provider(T value) {
        ObjectProvider<T> p = mock(ObjectProvider.class);
        when(p.getIfAvailable()).thenReturn(value);
        return p;
    }

    @BeforeEach
    void open() {
        try {
            DriverManagerDataSource ds = new DriverManagerDataSource(
                    System.getenv().getOrDefault("TEST_DB_URL", "jdbc:postgresql://localhost:5432/irc"),
                    System.getenv().getOrDefault("DB_USERNAME", "khi"), System.getenv().getOrDefault("DB_PASSWORD", ""));
            ds.getConnection().close();
            tm = new DataSourceTransactionManager(ds);
            jdbc = new NamedParameterJdbcTemplate(ds);
            Integer n = jdbc.getJdbcTemplate().queryForObject(
                    "SELECT count(*) FROM information_schema.columns WHERE table_name = 'publish_jobs' AND column_name = 'orphans_cleaned_at'", Integer.class);
            Assumptions.assumeTrue(n != null && n == 1, "migration 025 not applied in this database");
            tx = tm.getTransaction(new DefaultTransactionDefinition());
        } catch (java.sql.SQLException | org.springframework.jdbc.CannotGetJdbcConnectionException e) {
            Assumptions.abort("no local database: " + e.getMessage());
        }
        store = new PublishJobStore(jdbc);
        props = new CreateProperties();
        observer = mock(ItemObserver.class);
        when(observer.observe(any(), any(ItemRow.class))).thenAnswer(inv -> {
            ItemRow it = inv.getArgument(1);
            return script.getOrDefault(it.position(), Observation.of(PublishJobModel.I_UPLOADING));
        });
        targets = new PublishTargets(posts, stories, highlights, resolver, new LayoutService(props), mock(PostLayoutStore.class), gate,
                profiles, provider(chatStore), new ObjectMapper());
        ReflectionTestUtils.setField(targets, "moderationStore", moderation);
        ReflectionTestUtils.setField(targets, "postSettings", settings);
        when(gate.unapproved(any())).thenReturn(List.of());
        ThreadPoolTaskExecutor sync = new ThreadPoolTaskExecutor() {
            @Override public void execute(Runnable task) { kicked.add(task); }
        };
        service = new PublishJobService(store, props, observer, targets, new LayoutService(props), assets, new ObjectMapper(),
                mock(ProgressCache.class), mock(PublishJobEvents.class), mock(RateLimiter.class), new SimpleMeterRegistry(),
                mock(CreateAnalytics.class), tm, provider(null), provider(null), provider(null), provider(null), provider(null), sync);
        service.setRandom(() -> 0.5);
    }

    @AfterEach
    void rollback() { if (tx != null) tm.rollback(tx); }

    // ── helpers ──────────────────────────────────────────────────────────────

    private static ItemSpec image() { return new ItemSpec("IMAGE", 1000L, 800, 800, null, null, null, null, null, null); }

    private void asset(UUID id) {
        when(assets.findById(id)).thenReturn(Optional.of(MediaAsset.builder().id(id).ownerId(me).type(MediaAssetType.IMAGE).status(MediaStatus.READY).build()));
        when(resolver.resolve(eq(me), anyList())).thenReturn(new PostMediaResolver.Resolved(List.of("https://cdn/p.webp"), List.of("IMAGE"), List.of(id.toString()), "https://cdn/p-thumb.webp"));
    }

    private void ready() { script.put(0, new Observation(PublishJobModel.I_READY, null, 800, 800, null, 1000L, 1000L)); }

    private static AttachRequest media(UUID id) { return new AttachRequest(id, null, null, null, null, null, null); }

    private JobView imageJob(String kind, String key, UUID assetId) {
        JobView v = service.create(me, key, new CreateJobRequest(kind, List.of(image()), null, null, null, null, null, null, true)).job();
        asset(assetId);
        ready();
        service.attach(me, v.id(), 0, media(assetId));
        service.advanceById(v.id());
        return service.get(me, v.id());
    }

    // ── avatar and cover ─────────────────────────────────────────────────────

    @Test
    void anAvatarJobUploadsThenAppliesTheImageToTheProfileAndPublishes() {
        UUID assetId = UUID.randomUUID();
        JobView v = imageJob("AVATAR", "key-avatar-001", assetId);
        verify(profiles).applyProfileImage(me, false, assetId, "https://cdn/p.webp", "https://cdn/p-thumb.webp");
        assertThat(v.state()).isEqualTo("PUBLISHED");
        assertThat(v.targetKind()).isEqualTo("AVATAR");
        assertThat(v.targetId()).isEqualTo(assetId);
        assertThat(v.progressType()).isEqualTo("COMPLETE");
    }

    @Test
    void aCoverJobAppliesTheCoverNotTheAvatar() {
        UUID assetId = UUID.randomUUID();
        JobView v = imageJob("COVER", "key-cover-0001", assetId);
        verify(profiles).applyProfileImage(me, true, assetId, "https://cdn/p.webp", "https://cdn/p-thumb.webp");
        assertThat(v.state()).isEqualTo("PUBLISHED");
        assertThat(v.targetKind()).isEqualTo("COVER");
    }

    @Test
    void anAvatarThatIsHeldByModerationWaitsThenPublishesWhenApproved() {
        UUID assetId = UUID.randomUUID();
        when(gate.unapproved(any())).thenReturn(List.of(assetId));
        when(moderation.blockInfo(assetId)).thenReturn(Optional.of(new MediaModerationStore.BlockInfo(MediaModerationStore.HELD, true, true)));
        JobView v = imageJob("AVATAR", "key-avatar-002", assetId);
        assertThat(v.state()).isEqualTo("MODERATION_PENDING");           // fail closed: not published while held

        service.advanceById(v.id());
        assertThat(service.get(me, v.id()).state()).isEqualTo("MODERATION_PENDING");

        when(gate.unapproved(any())).thenReturn(List.of());               // a moderator approves it
        service.advanceById(v.id());
        assertThat(service.get(me, v.id()).state()).isEqualTo("PUBLISHED");
    }

    @Test
    void anAvatarThatModerationRefusesRejectsTheJobWithANeutralReason() {
        UUID assetId = UUID.randomUUID();
        when(gate.unapproved(any())).thenReturn(List.of(assetId));
        when(moderation.blockInfo(assetId)).thenReturn(Optional.of(new MediaModerationStore.BlockInfo(MediaModerationStore.REJECTED, true, true)));
        JobView v = imageJob("AVATAR", "key-avatar-003", assetId);
        assertThat(v.state()).isEqualTo("REJECTED");
        assertThat(v.reasonCode()).isEqualTo("MODERATION_NOT_APPROVED");          // no scores, no detail
        verify(profiles).clearProfileImage(me, false, assetId);                    // a refused image does not stay on the profile
    }

    @Test
    void cancellingAnAvatarJobWhileItIsHeldTakesTheImageOffTheProfile() {
        UUID assetId = UUID.randomUUID();
        when(gate.unapproved(any())).thenReturn(List.of(assetId));
        when(moderation.blockInfo(assetId)).thenReturn(Optional.of(new MediaModerationStore.BlockInfo(MediaModerationStore.HELD, true, true)));
        JobView v = imageJob("COVER", "key-cover-0002", assetId);
        assertThat(v.state()).isEqualTo("MODERATION_PENDING");
        service.cancel(me, v.id());
        assertThat(service.get(me, v.id()).state()).isEqualTo("CANCELLED");
        verify(profiles).clearProfileImage(me, true, assetId);
    }

    @Test
    void aPublishedAvatarIsNeverClearedByLaterAdvances() {
        UUID assetId = UUID.randomUUID();
        JobView v = imageJob("AVATAR", "key-avatar-004", assetId);
        service.advanceById(v.id());
        service.advanceById(v.id());
        verify(profiles, never()).clearProfileImage(any(), org.mockito.ArgumentMatchers.anyBoolean(), any());
        assertThat(service.get(me, v.id()).state()).isEqualTo("PUBLISHED");
    }

    // ── highlight ────────────────────────────────────────────────────────────

    @Test
    void aHighlightJobCreatesItThroughTheHighlightServiceWithTheJobsStableId() {
        UUID s1 = UUID.randomUUID(), s2 = UUID.randomUUID();
        UUID[] seen = new UUID[1];
        when(highlights.listFor(me)).thenReturn(List.of());
        when(highlights.createHighlight(eq(me), eq("Trips"), any(), eq(0), any())).thenAnswer(inv -> {
            seen[0] = inv.getArgument(4);
            return HighlightByAuthorEntity.builder().highlightId(seen[0]).build();
        });
        JobView v = service.create(me, "key-highlight-1", new CreateJobRequest("HIGHLIGHT", List.of(), null, null, null,
                new HighlightSpec("Trips", List.of(s1, s2), null), null, null, true)).job();
        new ArrayList<>(kicked).forEach(Runnable::run);
        org.springframework.transaction.support.TransactionSynchronizationUtils.triggerAfterCommit();
        new ArrayList<>(kicked).forEach(Runnable::run);
        service.advanceById(v.id());

        JobView done = service.get(me, v.id());
        assertThat(done.state()).isEqualTo("PUBLISHED");
        verify(highlights).addStoryToHighlight(seen[0], s1, me);
        verify(highlights).addStoryToHighlight(seen[0], s2, me);
        assertThat(done.targetId()).isEqualTo(seen[0]);
        assertThat(seen[0]).isEqualTo(PublishTargets.targetIdOf(store.find(v.id()).orElseThrow()));
    }

    // ── chat attachment ──────────────────────────────────────────────────────

    /** The chat pipeline's view of an attachment: built first, then registered (a stub inside a stub is not allowed). */
    private void chatIs(UUID id, AttachmentState state) {
        ChatAttachment a = mock(ChatAttachment.class);
        when(a.state()).thenReturn(state);
        when(chatStore.find(id)).thenReturn(Optional.of(a));
    }

    @Test
    void aChatAttachmentJobMirrorsTheChatPipelineAndPublishesWhenItIsReady() {
        UUID conversation = UUID.randomUUID(), attachment = UUID.randomUUID();
        chatIs(attachment, AttachmentState.PROCESSING);
        JobView v = service.create(me, "key-chat-00001", new CreateJobRequest("CHAT_ATTACHMENT", List.of(), null, null, null, null,
                new ChatSpec(conversation, attachment), null, true)).job();
        assertThat(v.items()).isEmpty();

        service.advanceById(v.id());
        assertThat(service.get(me, v.id()).state()).isNotIn("PUBLISHED", "REJECTED", "FAILED_FINAL");     // still being scanned

        chatIs(attachment, AttachmentState.READY);
        service.advanceById(v.id());
        JobView done = service.get(me, v.id());
        assertThat(done.state()).isEqualTo("PUBLISHED");
        assertThat(done.targetKind()).isEqualTo("CHAT_ATTACHMENT");
        assertThat(done.targetId()).isEqualTo(attachment);
    }

    @Test
    void aBlockedChatAttachmentRejectsTheJobAndNeverPublishes() {
        UUID attachment = UUID.randomUUID();
        chatIs(attachment, AttachmentState.BLOCKED);
        JobView v = service.create(me, "key-chat-00002", new CreateJobRequest("CHAT_ATTACHMENT", List.of(), null, null, null, null,
                new ChatSpec(UUID.randomUUID(), attachment), null, true)).job();
        service.advanceById(v.id());
        JobView done = service.get(me, v.id());
        assertThat(done.state()).isEqualTo("REJECTED");
        assertThat(done.reasonCode()).isEqualTo("MODERATION_NOT_APPROVED");
    }

    // ── the crash window: Cassandra written, job not saved ───────────────────

    /** A tiny stand-in for Cassandra: a post id that already exists is returned, as the real adoption does. */
    private final Map<UUID, PostByIdEntity> cassandra = new HashMap<>();

    @Test
    void aRetryAfterACrashBetweenTheCassandraWriteAndTheJobSaveCreatesExactlyOnePost() {
        boolean[] crashAfterWrite = {true};
        when(posts.createPost(any(), any(UUID.class))).thenAnswer(inv -> {
            UUID id = inv.getArgument(1);
            PostByIdEntity p = cassandra.computeIfAbsent(id, k -> {
                PostByIdEntity e = new PostByIdEntity();
                e.setId(k); e.setAuthorId(me); e.setStatus("PUBLISHED"); e.setPostType("EMBEDDED");
                return e;
            });
            if (crashAfterWrite[0]) { crashAfterWrite[0] = false; throw new RuntimeException("the process died after the Cassandra write"); }
            return p;
        });
        when(gate.hasWaits(any())).thenReturn(false);

        JobView v = service.create(me, "key-crash-0001", new CreateJobRequest("POST", List.of(image()), null,
                new PostSpec(null, "PUBLIC", "hello", null, null, null, null, null, null, null, null, null), null, null, null, null, true)).job();
        UUID assetId = UUID.randomUUID();
        asset(assetId);
        ready();
        service.attach(me, v.id(), 0, media(assetId));

        service.advanceById(v.id());                                  // attempt 1: writes the post, then "crashes"
        assertThat(cassandra).hasSize(1);
        assertThat(service.get(me, v.id()).state()).isNotEqualTo("PUBLISHED");
        assertThat(service.get(me, v.id()).targetId()).isNull();      // the job never learned about the post

        jdbc.update("UPDATE publish_jobs SET next_attempt_at = NULL WHERE id = :id", new MapSqlParameterSource("id", v.id()));
        service.advanceById(v.id());                                  // attempt 2: the retry

        JobView done = service.get(me, v.id());
        assertThat(done.state()).isEqualTo("PUBLISHED");
        assertThat(cassandra).as("exactly one post exists after the retry").hasSize(1);
        assertThat(done.targetId()).isEqualTo(cassandra.keySet().iterator().next());
        verify(posts, times(2)).createPost(any(), eq(done.targetId()));       // both attempts used the same id
    }

    @Test
    void theTargetIdIsStablePerJobAndDifferentAcrossJobs() {
        JobView a = service.create(me, "key-stable-001", new CreateJobRequest("POST", List.of(), null,
                new PostSpec(null, "PUBLIC", "a", null, null, null, null, null, null, null, null, null), null, null, null, null, false)).job();
        JobView b = service.create(me, "key-stable-002", new CreateJobRequest("POST", List.of(), null,
                new PostSpec(null, "PUBLIC", "b", null, null, null, null, null, null, null, null, null), null, null, null, null, false)).job();
        var rowA = store.find(a.id()).orElseThrow();
        var rowB = store.find(b.id()).orElseThrow();
        assertThat(PublishTargets.targetIdOf(rowA)).isEqualTo(PublishTargets.targetIdOf(rowA));
        assertThat(PublishTargets.targetIdOf(rowA)).isNotEqualTo(PublishTargets.targetIdOf(rowB));
        verify(posts, never()).createPost(any(), any(UUID.class));
    }
}
