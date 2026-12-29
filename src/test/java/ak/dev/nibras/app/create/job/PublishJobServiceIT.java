package ak.dev.nibras.app.create.job;

import ak.dev.nibras.app.common.cache.RateLimiter;
import ak.dev.nibras.app.common.exception.AppException;
import ak.dev.nibras.app.common.exception.BadRequestException;
import ak.dev.nibras.app.create.CreateAnalytics;
import ak.dev.nibras.app.create.CreateErasureStep;
import ak.dev.nibras.app.create.CreateProperties;
import ak.dev.nibras.app.create.draft.DraftStore;
import ak.dev.nibras.app.create.job.PublishJobDtos.*;
import ak.dev.nibras.app.create.job.PublishJobModel.ItemRow;
import ak.dev.nibras.app.create.job.PublishJobModel.Observation;
import ak.dev.nibras.app.create.job.PublishTargets.Created;
import ak.dev.nibras.app.create.job.PublishTargets.TargetState;
import ak.dev.nibras.app.create.layout.LayoutService;
import ak.dev.nibras.app.create.settings.CreatePreferencesService;
import ak.dev.nibras.app.media.entity.MediaAsset;
import ak.dev.nibras.app.media.enums.MediaAssetType;
import ak.dev.nibras.app.media.enums.MediaStatus;
import ak.dev.nibras.app.media.repository.MediaAssetRepository;
import ak.dev.nibras.app.media.service.MediaAssetService;
import ak.dev.nibras.app.post.cassandra.service.CassandraPostService;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.DefaultTransactionDefinition;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The publish-job flow against the LOCAL development database, inside ONE transaction that is always rolled back — nothing
 * persists. The media pipelines, the moderation workflow and the target services are scripted, so every state of the machine
 * can be reached on demand. Skipped when the database or migration 025 is absent.
 *
 * <p>What this proves that mocks cannot: the SQL itself (idempotency constraint, compare-and-set, row locks, cascades), the
 * state machine end to end, fail-closed moderation, retry caps, cancel cleanup and per-user isolation.</p>
 */
class PublishJobServiceIT {

    DataSourceTransactionManager tm;
    TransactionStatus tx;
    NamedParameterJdbcTemplate jdbc;

    PublishJobStore store;
    CreateProperties props;
    ItemObserver observer;
    PublishTargets targets;
    MediaAssetRepository assets;
    MediaAssetService assetService;
    CassandraPostService posts;
    PublishJobService service;
    DraftStore drafts;
    final List<Runnable> kicked = new ArrayList<>();

    final UUID me = UUID.randomUUID();
    final UUID other = UUID.randomUUID();
    final Map<Integer, Observation> script = new HashMap<>();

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
        props.getLimits().setMaxActiveJobsPerKind(3);
        observer = mock(ItemObserver.class);
        targets = mock(PublishTargets.class);
        assets = mock(MediaAssetRepository.class);
        assetService = mock(MediaAssetService.class);
        posts = mock(CassandraPostService.class);
        drafts = new DraftStore(jdbc);
        when(observer.observe(any(), any(ItemRow.class))).thenAnswer(inv -> {
            ItemRow it = inv.getArgument(1);
            return script.getOrDefault(it.position(), Observation.of(PublishJobModel.I_UPLOADING));
        });
        ThreadPoolTaskExecutor sync = new ThreadPoolTaskExecutor() {
            @Override public void execute(Runnable task) { kicked.add(task); }
        };
        service = new PublishJobService(store, props, observer, targets, new LayoutService(props), assets, new ObjectMapper(),
                mock(ProgressCache.class), mock(PublishJobEvents.class), mock(RateLimiter.class), new SimpleMeterRegistry(),
                mock(CreateAnalytics.class), tm, provider(drafts), provider(null), provider(assetService), provider(posts), provider(null), sync);
        when(targets.state(any())).thenReturn(TargetState.PENDING_REVIEW);
        service.setRandom(() -> 0.5);
    }

    @AfterEach
    void rollback() { if (tx != null) tm.rollback(tx); }

    // ── helpers ──────────────────────────────────────────────────────────────

    private static ItemSpec image(long bytes) { return new ItemSpec("IMAGE", bytes, 1000, 1250, null, null, null, null, null, null); }
    private static ItemSpec video(long bytes) { return new ItemSpec("VIDEO", bytes, 1080, 1920, 14_000, null, null, null, null, null); }

    private static PostSpec text(String t) { return new PostSpec(null, "PUBLIC", t, null, null, null, null, null, null, null, null, null); }

    private CreateJobRequest post(ItemSpec... items) {
        return new CreateJobRequest("POST", List.of(items), null, text("hello"), null, null, null, null, true);
    }

    private JobView create(UUID user, String key, ItemSpec... items) { return service.create(user, key, post(items)).job(); }

    private void asset(UUID id, UUID owner) {
        when(assets.findById(id)).thenReturn(Optional.of(MediaAsset.builder().id(id).ownerId(owner).type(MediaAssetType.IMAGE).status(MediaStatus.READY).build()));
    }

    private static AttachRequest media(UUID id) { return new AttachRequest(id, null, null, null, null, null, null); }

    private static String code(Throwable t) { return t instanceof AppException a ? a.getErrorCode() : t.getClass().getSimpleName(); }

    private JobView view(UUID id) { return service.get(me, id); }

    /** The test transaction never commits, so fire the after-commit hooks by hand and run what they queued on the executor. */
    private void kickAll() {
        org.springframework.transaction.support.TransactionSynchronizationUtils.triggerAfterCommit();
        new ArrayList<>(kicked).forEach(Runnable::run);
        kicked.clear();
    }

    private void ready(int position, long bytes) {
        script.put(position, new Observation(PublishJobModel.I_READY, null, 1000, 1250, null, bytes, bytes));
    }

    // ── create and idempotency ───────────────────────────────────────────────

    @Test
    void theSameIdempotencyKeyReturnsTheSameJobAndNeverACopy() {
        CreateResult first = service.create(me, "key-aaaa-0001", post(image(1000)));
        CreateResult again = service.create(me, "key-aaaa-0001", post(image(1000)));
        assertThat(first.created()).isTrue();
        assertThat(again.created()).isFalse();
        assertThat(again.job().id()).isEqualTo(first.job().id());
        Integer rows = jdbc.queryForObject("SELECT count(*) FROM publish_jobs WHERE user_id = :u", new MapSqlParameterSource("u", me), Integer.class);
        assertThat(rows).isEqualTo(1);
    }

    @Test
    void theSameKeyFromAnotherUserIsAnotherJob() {
        UUID a = create(me, "shared-key-01", image(10)).id();
        UUID b = create(other, "shared-key-01", image(10)).id();
        assertThat(a).isNotEqualTo(b);
    }

    @Test
    void theKeyIsRequiredAndMustLookLikeOne() {
        for (String bad : new String[]{null, "", "   ", "short", "has spaces in it 1234", "x".repeat(65)}) {
            assertThatThrownBy(() -> service.create(me, bad, post(image(10)))).as("key " + bad)
                    .isInstanceOfSatisfying(BadRequestException.class, e -> assertThat(e.getErrorCode()).isEqualTo("IDEMPOTENCY_KEY_REQUIRED"));
        }
    }

    @Test
    void aNewJobStartsPreparingWithNothingDoneAndTheRightActions() {
        JobView v = create(me, "key-new-0001", image(1000));
        assertThat(v.state()).isEqualTo("PREPARING");
        assertThat(v.label()).isEqualTo("job.preparing");
        assertThat(v.progressType()).isEqualTo("INDETERMINATE");
        assertThat(v.progressPct()).isZero();
        assertThat(v.allowedActions()).containsExactly("cancel");
        assertThat(v.items()).hasSize(1);
        assertThat(v.items().get(0).state()).isEqualTo("PENDING");
        assertThat(v.layout().frameRatio()).isEqualTo(0.8);
    }

    @Test
    void autoStartFalseLeavesADraftThatCanBeStarted() {
        CreateJobRequest req = new CreateJobRequest("POST", List.of(image(10)), null, text("x"), null, null, null, null, false);
        JobView v = service.create(me, "key-draft-001", req).job();
        assertThat(v.state()).isEqualTo("DRAFT");
        assertThat(v.allowedActions()).containsExactly("continue", "delete");
        assertThat(service.start(me, v.id()).state()).isEqualTo("PREPARING");
    }

    @Test
    void validationRefusesWhatCannotBeBuilt() {
        assertThatThrownBy(() -> service.create(me, "key-valid-001", post(java.util.Collections.nCopies(11, image(10)).toArray(new ItemSpec[0]))))
                .extracting(PublishJobServiceIT::code).isEqualTo("TOO_MANY_ITEMS");
        assertThatThrownBy(() -> service.create(me, "key-valid-002", new CreateJobRequest("REEL", List.of(image(10)), null, text("x"), null, null, null, null, true)))
                .extracting(PublishJobServiceIT::code).isEqualTo("INVALID_ITEMS");
        assertThatThrownBy(() -> service.create(me, "key-valid-003", new CreateJobRequest("DANCE", List.of(), null, null, null, null, null, null, true)))
                .extracting(PublishJobServiceIT::code).isEqualTo("INVALID_KIND");
        assertThatThrownBy(() -> service.create(me, "key-valid-004", new CreateJobRequest("POST", List.of(), null, text("  "), null, null, null, null, true)))
                .extracting(PublishJobServiceIT::code).isEqualTo("INVALID_ITEMS");
        assertThatThrownBy(() -> service.create(me, "key-valid-005", new CreateJobRequest("POST", List.of(image(10)),
                new LayoutSpec("GRID", null), text("x"), null, null, null, null, true)))
                .extracting(PublishJobServiceIT::code).isEqualTo("LAYOUT_INVALID");
        assertThatThrownBy(() -> service.create(me, "key-valid-006", new CreateJobRequest("AVATAR", List.of(video(10)), null, null, null, null, null, null, true)))
                .extracting(PublishJobServiceIT::code).isEqualTo("INVALID_ITEMS");
        assertThatThrownBy(() -> service.create(me, "key-valid-007", new CreateJobRequest("REEL", List.of(
                new ItemSpec("VIDEO", 10L, 1080, 1920, 200_000, null, null, null, null, null)), null, text("x"), null, null, null, null, true)))
                .extracting(PublishJobServiceIT::code).isEqualTo("INVALID_ITEMS");
    }

    @Test
    void anItemOnlyHasAKnownKindAndSaneFields() {
        assertThatThrownBy(() -> service.create(me, "key-item-0001", post(new ItemSpec("AUDIO", 1L, null, null, null, null, null, null, null, null))))
                .extracting(PublishJobServiceIT::code).isEqualTo("INVALID_ITEMS");
        assertThatThrownBy(() -> service.create(me, "key-item-0002", post(new ItemSpec("IMAGE", 1L, null, null, null, null, "SIDEWAYS", null, null, null))))
                .extracting(PublishJobServiceIT::code).isEqualTo("LAYOUT_INVALID");
        assertThatThrownBy(() -> service.create(me, "key-item-0003", post(new ItemSpec("IMAGE", 1L, null, null, null, null, null, new Focal(2.0, 0.5), null, null))))
                .extracting(PublishJobServiceIT::code).isEqualTo("INVALID_ITEMS");
        assertThatThrownBy(() -> service.create(me, "key-item-0004", post(new ItemSpec("IMAGE", 1L, null, null, null, null, null, null, "x".repeat(1001), null))))
                .extracting(PublishJobServiceIT::code).isEqualTo("INVALID_ITEMS");
    }

    @Test
    void tooManyUnfinishedJobsOfOneKindAreRefused() {
        for (int i = 0; i < 3; i++) create(me, "key-cap-000" + i, image(10));
        assertThatThrownBy(() -> create(me, "key-cap-0009", image(10))).extracting(PublishJobServiceIT::code).isEqualTo("TOO_MANY_ACTIVE_JOBS");
        // another kind is unaffected, and another user too
        assertThat(service.create(me, "key-cap-story", new CreateJobRequest("STORY", List.of(), null, null,
                new StorySpec("TEXT", "PUBLIC", "hi", 24, null), null, null, null, true)).created()).isTrue();
        assertThat(create(other, "key-cap-other", image(10)).state()).isEqualTo("PREPARING");
    }

    // ── the happy path, with honest progress ─────────────────────────────────

    @Test
    void aPhotoPostWalksTheWholeMachineToPublishedWithMonotonicProgress() {
        JobView v = create(me, "key-happy-001", image(1000));
        UUID id = v.id(), assetId = UUID.randomUUID();
        asset(assetId, me);
        List<Integer> seen = new ArrayList<>();
        seen.add(v.progressPct());

        v = service.phase(me, id, new PhaseRequest("COMPRESSING", 100, 0, null));
        assertThat(v.state()).isEqualTo("COMPRESSING");
        seen.add(v.progressPct());

        script.put(0, new Observation(PublishJobModel.I_UPLOADING, null, null, null, null, 1000L, 400L));
        v = service.attach(me, id, 0, media(assetId));
        assertThat(v.state()).isEqualTo("UPLOADING");
        assertThat(v.progressType()).isEqualTo("DETERMINATE");
        assertThat(v.items().get(0).bytesConfirmed()).isEqualTo(400L);
        assertThat(v.progressPct()).isEqualTo(46);           // 5 + 15 + 65 * 0.4
        seen.add(v.progressPct());

        ready(0, 1000);
        when(targets.create(any(), anyList())).thenReturn(new Created("POST", UUID.randomUUID(), TargetState.PUBLISHED));
        service.advanceById(id);
        v = view(id);
        assertThat(v.state()).isEqualTo("PUBLISHED");
        assertThat(v.progressType()).isEqualTo("COMPLETE");
        assertThat(v.progressPct()).isEqualTo(100);
        assertThat(v.targetId()).isNotNull();
        assertThat(v.allowedActions()).containsExactly("view");
        assertThat(v.finishedAt()).isNotNull();
        seen.add(v.progressPct());

        for (int i = 1; i < seen.size(); i++) assertThat(seen.get(i)).as("step " + i).isGreaterThanOrEqualTo(seen.get(i - 1));
        verify(targets, times(1)).create(any(), anyList());
    }

    @Test
    void advancingAPublishedJobAgainDoesNothingAndNeverCreatesASecondTarget() {
        JobView v = create(me, "key-once-0001", image(1000));
        UUID assetId = UUID.randomUUID();
        asset(assetId, me);
        ready(0, 1000);
        when(targets.create(any(), anyList())).thenReturn(new Created("POST", UUID.randomUUID(), TargetState.PUBLISHED));
        service.attach(me, v.id(), 0, media(assetId));
        service.advanceById(v.id());
        service.advanceById(v.id());
        service.advanceById(v.id());
        assertThat(view(v.id()).state()).isEqualTo("PUBLISHED");
        verify(targets, times(1)).create(any(), anyList());
    }

    @Test
    void aTextPostWithNoUploadsGoesStraightThroughOnTheAsyncPush() {
        JobView v = service.create(me, "key-text-0001", new CreateJobRequest("POST", List.of(), null, text("just words"), null, null, null, null, true)).job();
        assertThat(v.items()).isEmpty();
        when(targets.create(any(), anyList())).thenReturn(new Created("POST", UUID.randomUUID(), TargetState.PUBLISHED));
        kickAll();
        assertThat(view(v.id()).state()).isEqualTo("PUBLISHED");
    }

    @Test
    void layoutIsResolvedFromTheRealSizesWhenTheTargetIsCreated() {
        JobView v = create(me, "key-real-0001", new ItemSpec("IMAGE", 1000L, null, null, null, null, null, null, null, null));
        assertThat(v.layout().frameRatio()).isNull();          // sizes unknown at creation
        UUID assetId = UUID.randomUUID();
        asset(assetId, me);
        script.put(0, new Observation(PublishJobModel.I_READY, null, 1080, 1920, null, 1000L, 1000L));
        when(targets.create(any(), anyList())).thenAnswer(inv -> {
            List<ItemRow> items = inv.getArgument(1);
            assertThat(items.get(0).width()).isEqualTo(1080);          // the real size, learned from the pipeline
            assertThat(items.get(0).height()).isEqualTo(1920);
            return new Created("POST", UUID.randomUUID(), TargetState.PUBLISHED);
        });
        service.attach(me, v.id(), 0, media(assetId));
        service.advanceById(v.id());
        assertThat(view(v.id()).state()).isEqualTo("PUBLISHED");
    }

    // ── moderation: fail closed ──────────────────────────────────────────────

    @Test
    void aPostThatIsNotApprovedYetWaitsInModerationAndIsPublishedOnlyOnApproval() {
        JobView v = create(me, "key-mod-00001", image(1000));
        UUID assetId = UUID.randomUUID();
        asset(assetId, me);
        ready(0, 1000);
        UUID target = UUID.randomUUID();
        when(targets.create(any(), anyList())).thenReturn(new Created("POST", target, TargetState.PENDING_REVIEW));
        service.attach(me, v.id(), 0, media(assetId));
        service.advanceById(v.id());
        JobView waiting = view(v.id());
        assertThat(waiting.state()).isEqualTo("MODERATION_PENDING");
        assertThat(waiting.label()).isEqualTo("job.review");
        assertThat(waiting.progressType()).isEqualTo("INDETERMINATE");
        assertThat(waiting.targetId()).isEqualTo(target);
        assertThat(waiting.progressPct()).isLessThan(100);          // never "done" before approval
        assertThat(waiting.allowedActions()).isEmpty();

        when(targets.state(any())).thenReturn(TargetState.PENDING_REVIEW);
        service.advanceById(v.id());
        assertThat(view(v.id()).state()).isEqualTo("MODERATION_PENDING");

        when(targets.state(any())).thenReturn(TargetState.PUBLISHED);
        service.advanceById(v.id());
        assertThat(view(v.id()).state()).isEqualTo("PUBLISHED");
    }

    @Test
    void aRejectionIsNeutralAndNothingElseIsExposed() {
        JobView v = create(me, "key-rej-00001", image(1000));
        UUID assetId = UUID.randomUUID();
        asset(assetId, me);
        ready(0, 1000);
        when(targets.create(any(), anyList())).thenReturn(new Created("POST", UUID.randomUUID(), TargetState.PENDING_REVIEW));
        service.attach(me, v.id(), 0, media(assetId));
        service.advanceById(v.id());
        when(targets.state(any())).thenReturn(TargetState.REJECTED);
        service.advanceById(v.id());
        JobView r = view(v.id());
        assertThat(r.state()).isEqualTo("REJECTED");
        assertThat(r.reasonCode()).isEqualTo("MODERATION_NOT_APPROVED");
        assertThat(r.failCode()).isNull();
        assertThat(r.allowedActions()).containsExactly("appeal", "delete");
        String json = new com.fasterxml.jackson.databind.ObjectMapper().findAndRegisterModules().valueToTree(r).toString().toLowerCase();
        assertThat(json).doesNotContain("score").doesNotContain("nsfw").doesNotContain("categor");
    }

    @Test
    void aRejectedItemNeverCreatesAnything() {
        JobView v = create(me, "key-item-rej1", image(1000), image(1000));
        UUID a = UUID.randomUUID(), b = UUID.randomUUID();
        asset(a, me);
        asset(b, me);
        service.attach(me, v.id(), 0, media(a));
        service.attach(me, v.id(), 1, media(b));
        script.put(0, new Observation(PublishJobModel.I_READY, null, 1000, 1250, null, 1000L, 1000L));
        script.put(1, Observation.rejected());
        service.advanceById(v.id());
        JobView r = view(v.id());
        assertThat(r.state()).isEqualTo("REJECTED");
        assertThat(r.reasonCode()).isEqualTo("MODERATION_NOT_APPROVED");
        verify(targets, never()).create(any(), anyList());          // one rejected item holds the WHOLE post
    }

    @Test
    void textModerationBlockingAtCreationRejectsTheJobNeutrally() {
        JobView v = service.create(me, "key-txtblk-01", new CreateJobRequest("POST", List.of(), null, text("blocked words"), null, null, null, null, true)).job();
        when(targets.create(any(), anyList())).thenThrow(new AppException("rejected", HttpStatus.UNPROCESSABLE_ENTITY, "CONTENT_REJECTED"));
        kickAll();
        JobView r = view(v.id());
        assertThat(r.state()).isEqualTo("REJECTED");
        assertThat(r.reasonCode()).isEqualTo("MODERATION_NOT_APPROVED");
    }

    // ── failures and retries ─────────────────────────────────────────────────

    @Test
    void aVideoThatCannotFitIsFinalWithATrimHint() {
        JobView v = create(me, "key-big-00001", video(80_000_000));
        JobView f = service.phase(me, v.id(), new PhaseRequest(null, null, 0, "VIDEO_TOO_LARGE"));
        assertThat(f.state()).isEqualTo("FAILED_FINAL");
        assertThat(f.failCode()).isEqualTo("VIDEO_TOO_LARGE");
        assertThat(f.failHint()).isEqualTo("TRIM");
        assertThat(f.retryable()).isFalse();
        assertThat(f.allowedActions()).containsExactly("trim", "delete");
        assertThatThrownBy(() -> service.retry(me, v.id())).extracting(PublishJobServiceIT::code).isEqualTo("ILLEGAL_TRANSITION");
    }

    @Test
    void networkLossIsRetryableAndRetryResumesFromTheRightPlace() {
        JobView v = create(me, "key-net-00001", image(1000));
        JobView f = service.phase(me, v.id(), new PhaseRequest(null, null, null, "NETWORK_LOST"));
        assertThat(f.state()).isEqualTo("FAILED_RETRYABLE");
        assertThat(f.retryable()).isTrue();
        assertThat(f.failHint()).isEqualTo("RETRY_NOW");
        assertThat(f.progressType()).isEqualTo("FROZEN");
        assertThat(f.allowedActions()).containsExactly("retry", "cancel");
        JobView back = service.retry(me, v.id());
        assertThat(back.state()).isEqualTo("UPLOADING");       // nothing was attached yet: upload again
        assertThat(back.failCode()).isNull();
    }

    @Test
    void retryingWithEverythingUploadedGoesStraightToProcessing() {
        JobView v = create(me, "key-net-00002", image(1000));
        UUID assetId = UUID.randomUUID();
        asset(assetId, me);
        service.attach(me, v.id(), 0, media(assetId));
        service.phase(me, v.id(), new PhaseRequest(null, null, null, "SERVER_BUSY"));
        assertThat(service.retry(me, v.id()).state()).isEqualTo("PROCESSING");
    }

    @Test
    void theNumberOfManualRetriesIsCapped() {
        JobView v = create(me, "key-cap-retry1", image(1000));
        for (int i = 0; i < props.getRetry().getMaxAttempts(); i++) {
            service.phase(me, v.id(), new PhaseRequest(null, null, null, "NETWORK_LOST"));
            assertThat(service.retry(me, v.id()).state()).as("retry " + i).isEqualTo("UPLOADING");
        }
        service.phase(me, v.id(), new PhaseRequest(null, null, null, "NETWORK_LOST"));
        JobView last = service.retry(me, v.id());
        assertThat(last.state()).isEqualTo("FAILED_FINAL");
        assertThat(last.failCode()).isEqualTo("RETRIES_EXHAUSTED");
    }

    @Test
    void aServerHiccupBacksOffThenGivesUpToRetryableAfterTheCap() {
        JobView v = create(me, "key-hic-00001", image(1000));
        UUID assetId = UUID.randomUUID();
        asset(assetId, me);
        ready(0, 1000);
        when(targets.create(any(), anyList())).thenThrow(new IllegalStateException("cassandra is having a moment"));
        service.attach(me, v.id(), 0, media(assetId));
        service.advanceById(v.id());
        assertThat(view(v.id()).state()).isEqualTo("PROCESSING");          // still trying
        JobModelPeek peek = peek(v.id());
        assertThat(peek.attempts()).isEqualTo(1);
        assertThat(peek.nextAttemptAt()).isAfter(Instant.now());           // backing off, not hammering
        for (int i = 2; i <= props.getRetry().getMaxAttempts(); i++) {
            jdbc.update("UPDATE publish_jobs SET next_attempt_at = NULL WHERE id = :id", new MapSqlParameterSource("id", v.id()));
            service.advanceById(v.id());
        }
        JobView failed = view(v.id());
        assertThat(failed.state()).isEqualTo("FAILED_RETRYABLE");
        assertThat(failed.failCode()).isEqualTo("TARGET_CREATE_FAILED");
        assertThat(failed.failHint()).isEqualTo("RETRY_LATER");
        verify(targets, times(props.getRetry().getMaxAttempts())).create(any(), anyList());
    }

    @Test
    void aJobStillBackingOffIsNotRetriedEarly() {
        JobView v = create(me, "key-hic-00002", image(1000));
        UUID assetId = UUID.randomUUID();
        asset(assetId, me);
        ready(0, 1000);
        when(targets.create(any(), anyList())).thenThrow(new IllegalStateException("boom"));
        service.attach(me, v.id(), 0, media(assetId));
        service.advanceById(v.id());
        service.advanceById(v.id());
        service.advanceById(v.id());
        verify(targets, times(1)).create(any(), anyList());          // the backoff held the other two back
    }

    @Test
    void anOutOfBandClientErrorFromTheTargetIsFinalNotEndlessRetries() {
        JobView v = service.create(me, "key-4xx-00001", new CreateJobRequest("POST", List.of(), null, text("x"), null, null, null, null, true)).job();
        when(targets.create(any(), anyList())).thenThrow(new BadRequestException("bad topic", "INVALID_TOPIC"));
        kickAll();
        JobView r = view(v.id());
        assertThat(r.state()).isIn("FAILED_FINAL", "FAILED_RETRYABLE");
        assertThat(r.failCode()).isEqualTo("TARGET_CREATE_FAILED");
    }

    @Test
    void anUploadThatNeverArrivesBecomesRetryableInsteadOfSpinningForever() {
        props.getSweeper().setIdleUploadMinutes(1);
        JobView v = create(me, "key-idle-00001", image(1000));
        service.phase(me, v.id(), new PhaseRequest("UPLOADING", null, null, null));
        jdbc.update("UPDATE publish_jobs SET updated_at = now() - interval '5 minutes' WHERE id = :id", new MapSqlParameterSource("id", v.id()));
        service.advanceById(v.id());
        JobView r = view(v.id());
        assertThat(r.state()).isEqualTo("FAILED_RETRYABLE");
        assertThat(r.failCode()).isEqualTo("NETWORK_LOST");
    }

    // ── the state machine, from outside ──────────────────────────────────────

    @Test
    void illegalMovesAreRefusedWithTheCurrentStateInTheDetails() {
        JobView v = create(me, "key-ill-00001", image(1000));
        assertThatThrownBy(() -> service.retry(me, v.id())).isInstanceOfSatisfying(AppException.class, e -> {
            assertThat(e.getErrorCode()).isEqualTo("ILLEGAL_TRANSITION");
            assertThat(e.getStatus()).isEqualTo(HttpStatus.CONFLICT);
            assertThat(e.getDetails()).containsEntry("state", "PREPARING");
        });
        service.cancel(me, v.id());
        assertThatThrownBy(() -> service.phase(me, v.id(), new PhaseRequest("UPLOADING", null, null, null))).extracting(PublishJobServiceIT::code).isEqualTo("ILLEGAL_TRANSITION");
        assertThatThrownBy(() -> service.attach(me, v.id(), 0, media(UUID.randomUUID()))).extracting(PublishJobServiceIT::code).isEqualTo("ILLEGAL_TRANSITION");
        assertThatThrownBy(() -> service.pause(me, v.id(), null)).extracting(PublishJobServiceIT::code).isEqualTo("ILLEGAL_TRANSITION");
    }

    @Test
    void aPublishedJobCanNotBeCancelledOrFailedOrChanged() {
        JobView v = service.create(me, "key-pub-00001", new CreateJobRequest("POST", List.of(), null, text("x"), null, null, null, null, true)).job();
        when(targets.create(any(), anyList())).thenReturn(new Created("POST", UUID.randomUUID(), TargetState.PUBLISHED));
        kickAll();
        assertThat(view(v.id()).state()).isEqualTo("PUBLISHED");
        assertThatThrownBy(() -> service.cancel(me, v.id())).extracting(PublishJobServiceIT::code).isEqualTo("ILLEGAL_TRANSITION");
        assertThatThrownBy(() -> service.phase(me, v.id(), new PhaseRequest(null, null, null, "NETWORK_LOST"))).extracting(PublishJobServiceIT::code).isEqualTo("ILLEGAL_TRANSITION");
        assertThatThrownBy(() -> service.pause(me, v.id(), null)).extracting(PublishJobServiceIT::code).isEqualTo("ILLEGAL_TRANSITION");
    }

    @Test
    void phaseAcceptsOnlyTheThreeClientPhases() {
        JobView v = create(me, "key-phs-00001", image(1000));
        for (String bad : new String[]{"PUBLISHED", "PROCESSING", "MODERATION_PENDING", "WHATEVER", null}) {
            assertThatThrownBy(() -> service.phase(me, v.id(), new PhaseRequest(bad, null, null, null))).as("phase " + bad)
                    .extracting(PublishJobServiceIT::code).isEqualTo("INVALID_ITEMS");
        }
        assertThatThrownBy(() -> service.phase(me, v.id(), new PhaseRequest(null, null, null, "NOT_A_CODE"))).extracting(PublishJobServiceIT::code).isEqualTo("INVALID_ITEMS");
    }

    @Test
    void compressionProgressNeverGoesBackward() {
        JobView v = create(me, "key-cmp-00001", video(20_000_000));
        service.phase(me, v.id(), new PhaseRequest("COMPRESSING", 60, 0, null));
        JobView at60 = view(v.id());
        service.phase(me, v.id(), new PhaseRequest("COMPRESSING", 20, 0, null));          // a restarted encode reports less
        JobView after = view(v.id());
        assertThat(after.progressPct()).isGreaterThanOrEqualTo(at60.progressPct());
        assertThat(at60.progressType()).isEqualTo("DETERMINATE");           // video compression shows a real percent
        assertThat(at60.progressPct()).isEqualTo(3 + 18);                   // preparing 3 + 30 * 0.6
    }

    @Test
    void pauseFreezesTheJobAndResumeContinuesFromWhereItWas() {
        JobView v = create(me, "key-pau-00001", image(1000));
        service.phase(me, v.id(), new PhaseRequest("UPLOADING", null, null, null));
        JobView p = service.pause(me, v.id(), "WIFI_ONLY");
        assertThat(p.state()).isEqualTo("PAUSED");
        assertThat(p.pausedReason()).isEqualTo("WIFI_ONLY");
        assertThat(p.progressType()).isEqualTo("FROZEN");
        assertThat(p.allowedActions()).containsExactly("resume", "cancel");
        assertThat(service.pause(me, v.id(), "USER").state()).isEqualTo("PAUSED");           // pausing twice is harmless
        JobView r = service.resume(me, v.id());
        assertThat(r.state()).isEqualTo("UPLOADING");
        assertThat(r.pausedReason()).isNull();
        assertThatThrownBy(() -> service.pause(me, v.id(), "BECAUSE")).extracting(PublishJobServiceIT::code).isEqualTo("INVALID_ITEMS");
    }

    // ── cancel ───────────────────────────────────────────────────────────────

    @Test
    void cancelStopsTheJobAndATargetThatExistsButIsHiddenIsTakenBack() {
        JobView v = create(me, "key-can-00001", image(1000));
        UUID assetId = UUID.randomUUID(), target = UUID.randomUUID();
        asset(assetId, me);
        ready(0, 1000);
        when(targets.create(any(), anyList())).thenReturn(new Created("POST", target, TargetState.PENDING_REVIEW));
        service.attach(me, v.id(), 0, media(assetId));
        service.advanceById(v.id());
        assertThat(view(v.id()).state()).isEqualTo("MODERATION_PENDING");
        JobView c = service.cancel(me, v.id());
        assertThat(c.state()).isEqualTo("CANCELLED");
        assertThat(c.finishedAt()).isNotNull();
        verify(posts).deletePost(target);
        assertThat(service.cancel(me, v.id()).state()).isEqualTo("CANCELLED");          // cancelling again is harmless
        verify(posts, times(1)).deletePost(target);
    }

    @Test
    void cancellingBeforeAnythingWasCreatedTouchesNoTarget() {
        JobView v = create(me, "key-can-00002", image(1000));
        assertThat(service.cancel(me, v.id()).state()).isEqualTo("CANCELLED");
        verify(posts, never()).deletePost(any());
        verify(targets, never()).create(any(), anyList());
    }

    @Test
    void theUploadsOfACancelledJobAreDeletedAfterTheTtlAndOnlyOnce() {
        JobView v = create(me, "key-orph-0001", image(1000));
        UUID assetId = UUID.randomUUID();
        asset(assetId, me);
        service.attach(me, v.id(), 0, media(assetId));
        service.cancel(me, v.id());
        PublishJobSweeper sweeper = new PublishJobSweeper(store, service, props, provider(assetService), provider(drafts), provider(null));

        assertThat(sweeper.cleanupOrphansNow()).isZero();          // too soon: the TTL has not passed
        verify(assetService, never()).delete(any(), any());

        jdbc.update("UPDATE publish_jobs SET finished_at = now() - interval '2 days' WHERE id = :id", new MapSqlParameterSource("id", v.id()));
        assertThat(sweeper.cleanupOrphansNow()).isEqualTo(1);
        verify(assetService).delete(me, assetId);
        assertThat(sweeper.cleanupOrphansNow()).isZero();          // marked cleaned: never deleted twice
        verify(assetService, times(1)).delete(me, assetId);
    }

    @Test
    void aPublishedJobsUploadsAreNeverTreatedAsOrphans() {
        JobView v = create(me, "key-orph-0002", image(1000));
        UUID assetId = UUID.randomUUID();
        asset(assetId, me);
        ready(0, 1000);
        when(targets.create(any(), anyList())).thenReturn(new Created("POST", UUID.randomUUID(), TargetState.PUBLISHED));
        service.attach(me, v.id(), 0, media(assetId));
        service.advanceById(v.id());
        jdbc.update("UPDATE publish_jobs SET finished_at = now() - interval '9 days' WHERE id = :id", new MapSqlParameterSource("id", v.id()));
        new PublishJobSweeper(store, service, props, provider(assetService), provider(drafts), provider(null)).cleanupOrphansNow();
        verify(assetService, never()).delete(any(), any());
    }

    // ── attach ───────────────────────────────────────────────────────────────

    @Test
    void anUploadThatIsNotYoursIsNotFoundAndNeverAttached() {
        JobView v = create(me, "key-att-00001", image(1000));
        UUID theirs = UUID.randomUUID();
        asset(theirs, other);
        assertThatThrownBy(() -> service.attach(me, v.id(), 0, media(theirs))).extracting(PublishJobServiceIT::code).isEqualTo("MEDIA_NOT_FOUND");
        UUID missing = UUID.randomUUID();
        when(assets.findById(missing)).thenReturn(Optional.empty());
        assertThatThrownBy(() -> service.attach(me, v.id(), 0, media(missing))).extracting(PublishJobServiceIT::code).isEqualTo("MEDIA_NOT_FOUND");
        assertThat(view(v.id()).items().get(0).mediaId()).isNull();
    }

    @Test
    void attachNeedsExactlyOneUploadReference() {
        JobView v = create(me, "key-att-00002", image(1000));
        assertThatThrownBy(() -> service.attach(me, v.id(), 0, new AttachRequest(null, null, null, null, null, null, null))).extracting(PublishJobServiceIT::code).isEqualTo("INVALID_ITEMS");
        assertThatThrownBy(() -> service.attach(me, v.id(), 0, new AttachRequest(UUID.randomUUID(), UUID.randomUUID(), null, null, null, null, null))).extracting(PublishJobServiceIT::code).isEqualTo("INVALID_ITEMS");
        assertThatThrownBy(() -> service.attach(me, v.id(), 7, media(UUID.randomUUID()))).extracting(PublishJobServiceIT::code).isEqualTo("INVALID_ITEMS");
    }

    @Test
    void attachingTheSameUploadTwiceIsHarmlessButADifferentOneIsAConflict() {
        JobView v = create(me, "key-att-00003", image(1000));
        UUID a = UUID.randomUUID(), b = UUID.randomUUID();
        asset(a, me);
        asset(b, me);
        service.attach(me, v.id(), 0, media(a));
        service.attach(me, v.id(), 0, media(a));
        assertThatThrownBy(() -> service.attach(me, v.id(), 0, media(b))).extracting(PublishJobServiceIT::code).isEqualTo("ITEM_ALREADY_ATTACHED");
    }

    @Test
    void duplicateTapsOnShareNeverMakeTwoJobs() {
        for (int i = 0; i < 5; i++) service.create(me, "key-tap-00001", post(image(10)));
        Integer rows = jdbc.queryForObject("SELECT count(*) FROM publish_jobs WHERE user_id = :u", new MapSqlParameterSource("u", me), Integer.class);
        assertThat(rows).isEqualTo(1);
    }

    // ── isolation and listing ────────────────────────────────────────────────

    @Test
    void someoneElsesJobIsAPlain404ForEveryAction() {
        UUID id = create(me, "key-iso-00001", image(1000)).id();
        for (java.util.function.Consumer<UUID> act : List.<java.util.function.Consumer<UUID>>of(
                j -> service.get(other, j), j -> service.cancel(other, j), j -> service.retry(other, j), j -> service.pause(other, j, null),
                j -> service.resume(other, j), j -> service.start(other, j), j -> service.attach(other, j, 0, media(UUID.randomUUID())),
                j -> service.phase(other, j, new PhaseRequest("UPLOADING", null, null, null)))) {
            assertThatThrownBy(() -> act.accept(id)).isInstanceOfSatisfying(AppException.class, e -> {
                assertThat(e.getErrorCode()).isEqualTo("JOB_NOT_FOUND");
                assertThat(e.getStatus()).isEqualTo(HttpStatus.NOT_FOUND);
            });
        }
        assertThat(view(id).state()).isEqualTo("PREPARING");          // untouched
        assertThat(service.viewForStream(other, id)).isNull();
    }

    @Test
    void listingShowsOnlyMyJobsNewestFirstWithFiltersAndPaging() {
        UUID a = create(me, "key-lst-00001", image(10)).id();
        UUID b = create(me, "key-lst-00002", image(10)).id();
        create(other, "key-lst-00003", image(10));
        service.cancel(me, a);
        JobPage all = service.list(me, null, null, false, null, 20);
        assertThat(all.items()).extracting(JobView::id).containsExactly(b, a);
        assertThat(service.list(me, List.of("CANCELLED"), null, false, null, 20).items()).extracting(JobView::id).containsExactly(a);
        assertThat(service.list(me, null, null, true, null, 20).items()).extracting(JobView::id).containsExactly(b);
        assertThat(service.list(me, List.of("PREPARING,CANCELLED"), null, false, null, 20).items()).hasSize(2);
        assertThat(service.list(me, null, "STORY", false, null, 20).items()).isEmpty();
        JobPage first = service.list(me, null, null, false, null, 1);
        assertThat(first.items()).hasSize(1);
        assertThat(first.nextCursor()).isNotNull();
        assertThat(service.list(me, null, null, false, first.nextCursor(), 1).items()).hasSize(1);
        assertThatThrownBy(() -> service.list(me, List.of("NOPE"), null, false, null, 20)).extracting(PublishJobServiceIT::code).isEqualTo("INVALID_ITEMS");
        assertThatThrownBy(() -> service.list(me, null, null, false, "not-a-time", 20)).extracting(PublishJobServiceIT::code).isEqualTo("INVALID_CURSOR");
    }

    @Test
    void theSweeperLooksOnlyAtServerDrivenJobsThatAreDue() {
        JobView up = create(me, "key-swp-00001", image(10));
        service.phase(me, up.id(), new PhaseRequest("UPLOADING", null, null, null));
        JobView text = service.create(me, "key-swp-00002", new CreateJobRequest("POST", List.of(), null, text("t"), null, null, null, null, true)).job();
        JobView paused = create(me, "key-swp-00003", image(10));
        service.phase(me, paused.id(), new PhaseRequest("UPLOADING", null, null, null));
        service.pause(me, paused.id(), null);
        List<UUID> driven = store.serverDrivenIds(100);
        assertThat(driven).contains(up.id()).doesNotContain(paused.id());
        assertThat(store.readyToStartIds(100)).contains(text.id()).doesNotContain(up.id());
        jdbc.update("UPDATE publish_jobs SET next_attempt_at = now() + interval '1 hour' WHERE id = :id", new MapSqlParameterSource("id", up.id()));
        assertThat(store.serverDrivenIds(100)).doesNotContain(up.id());          // still backing off
    }

    // ── retention and erasure ────────────────────────────────────────────────

    @Test
    void retentionRemovesOldFinishedJobsAndKeepsActiveOnes() {
        UUID done = create(me, "key-ret-00001", image(10)).id();
        UUID live = create(me, "key-ret-00002", image(10)).id();
        service.cancel(me, done);
        jdbc.update("UPDATE publish_jobs SET finished_at = now() - interval '90 days', orphans_cleaned_at = now() WHERE id = :id", new MapSqlParameterSource("id", done));
        new PublishJobSweeper(store, service, props, provider(assetService), provider(drafts), provider(null)).retentionNow();
        assertThat(store.find(done)).isEmpty();
        assertThat(store.find(live)).isPresent();
    }

    @Test
    void erasingAnAccountRemovesItsJobsDraftsAndPreferencesAndDeletesNeverUsedUploads() {
        JobView v = create(me, "key-era-00001", image(1000));
        UUID assetId = UUID.randomUUID();
        asset(assetId, me);
        service.attach(me, v.id(), 0, media(assetId));
        create(other, "key-era-00002", image(10));
        UUID draft = UUID.randomUUID();
        drafts.upsert(draft, me, "POST", "{\"caption\":\"x\"}");
        CreatePreferencesService prefs = new CreatePreferencesService(jdbc);
        prefs.put(me, new CreatePreferencesService.PrefsUpdate(true, null, "SQUARE", null));

        new CreateErasureStep(store, drafts, prefs, provider(assetService)).run(me);
        new CreateErasureStep(store, drafts, prefs, provider(assetService)).run(me);          // idempotent: a retried step is harmless

        assertThat(store.find(v.id())).isEmpty();
        assertThat(drafts.find(me, draft)).isEmpty();
        assertThat(prefs.get(me)).isEqualTo(CreatePreferencesService.Prefs.defaults());
        verify(assetService, times(1)).delete(me, assetId);           // the second run finds no jobs left
        assertThat(store.list(other, null, null, false, null, 10)).hasSize(1);          // nobody else's data is touched
        Integer items = jdbc.queryForObject("SELECT count(*) FROM publish_job_items WHERE job_id = :id", new MapSqlParameterSource("id", v.id()), Integer.class);
        assertThat(items).isZero();          // items go with their job (cascade)
    }

    // ── small helpers on the raw row ─────────────────────────────────────────

    private record JobModelPeek(int attempts, Instant nextAttemptAt) { }

    private JobModelPeek peek(UUID id) {
        var row = store.find(id).orElseThrow();
        return new JobModelPeek(row.attempts(), row.nextAttemptAt());
    }
}
