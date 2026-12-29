package ak.dev.nibras.app.feed.reels;

import ak.dev.nibras.app.feed.config.FeedProperties;
import ak.dev.nibras.app.feed.core.ReelRanker;
import ak.dev.nibras.app.feed.core.TestPoolPolicy;
import ak.dev.nibras.app.feed.core.TestPoolPolicy.Verdict;
import ak.dev.nibras.app.feed.reels.ReelCatalog.ReelMeta;
import ak.dev.nibras.app.post.cassandra.entity.ReelsByDayEntity;
import ak.dev.nibras.app.post.cassandra.repository.ReelsByDayRepository;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Acceptance #18 (ramp advances only when the LCB beats the cohort baseline) and #19 (rising report rate holds). */
class TestPoolServiceTest {

    private final FeedProperties props = new FeedProperties();
    private ReelStore store;
    private ReelCatalog catalog;
    private ReelsByDayRepository byDay;
    private ReelTestPoolService service;
    private final UUID reel = UUID.randomUUID();

    @BeforeEach
    void setUp() {
        store = mock(ReelStore.class);
        catalog = mock(ReelCatalog.class);
        byDay = mock(ReelsByDayRepository.class);
        service = new ReelTestPoolService(store, catalog, byDay, props, mock(StringRedisTemplate.class), new SimpleMeterRegistry());
        when(store.cohortBaseline(any(), any(), any())).thenReturn(ReelRanker.Baseline.defaults(props.getReels()));
    }

    private ReelStore.PoolRow pool(int stage, long imps, long qviews, long completions, long reports, long hides) {
        return new ReelStore.PoolRow(reel, UUID.randomUUID(), stage, "15-30", "ckb", 7, imps, qviews, completions,
                0, 0, 0, hides, reports, 0, 0, 0, 0, Instant.now(), null, null, Instant.now());
    }

    private ReelMeta meta(UUID id, String status) {
        return new ReelMeta(id, UUID.randomUUID(), status, "PUBLIC", 7, "text", Instant.now(), 20_000, true, null, null, "ckb", "15-30");
    }

    @Test @DisplayName("#18 a PUBLISHED new Reel is enrolled at stage 1; one still held by moderation is not enrolled")
    void enrolment() {
        UUID ok = UUID.randomUUID(), pending = UUID.randomUUID();
        when(byDay.firstPage(anyString(), anyInt())).thenReturn(List.of(
                new ReelsByDayEntity("d", Instant.now(), ok, UUID.randomUUID(), "t", "u"),
                new ReelsByDayEntity("d", Instant.now(), pending, UUID.randomUUID(), "t", "u")));
        when(store.pools(any())).thenReturn(Map.of());
        when(catalog.load(any())).thenReturn(Map.of(ok, meta(ok, "PUBLISHED"), pending, meta(pending, "PENDING_REVIEW")));
        when(store.enroll(eq(ok), any(), any(), any(), any(), any())).thenReturn(true);

        service.enrollNew();

        verify(store).enroll(eq(ok), any(), eq("15-30"), eq("ckb"), eq(7), any());
        verify(store, never()).enroll(eq(pending), any(), any(), any(), any(), any());
    }

    @Test @DisplayName("#18 stage 1 advances only when the completion LCB beats the cohort baseline")
    void advancesOnlyWhenLcbBeatsBaseline() {
        // 100 qualified viewers (the seed audience): 62% completed — LCB ≈ 0.54 > 0.30
        var d = service.evaluate(pool(1, 100, 100, 62, 0, 0), new HashMap<>());
        assertThat(d.verdict()).isEqualTo(Verdict.ADVANCE);
        assertThat(d.nextStage()).isEqualTo(TestPoolPolicy.EXPAND);
        verify(store).advance(eq(reel), eq(2), any());

        // a Reel whose point estimate looks fine (33%) but whose LOWER bound does not
        reset(store);
        when(store.cohortBaseline(any(), any(), any())).thenReturn(ReelRanker.Baseline.defaults(props.getReels()));
        var d2 = service.evaluate(pool(1, 100, 100, 33, 0, 0), new HashMap<>());
        assertThat(d2.verdict()).isEqualTo(Verdict.STAY);
        verify(store, never()).advance(any(), anyInt(), any());
    }

    @Test @DisplayName("#18 a niche Reel is judged on its own cohort: a strong cohort baseline blocks it, a weak one does not")
    void cohortBaselineDecides() {
        when(store.cohortBaseline(any(), any(), any())).thenReturn(new ReelRanker.Baseline(0.70, 0.55, 0.01, 0.012, 0.004));
        assertThat(service.evaluate(pool(1, 100, 100, 62, 0, 0), new HashMap<>()).verdict()).isEqualTo(Verdict.STAY);
    }

    @Test @DisplayName("#18 it keeps collecting until the stage audience is reached")
    void collecting() {
        assertThat(service.evaluate(pool(1, 40, 40, 38, 0, 0), new HashMap<>()).reason()).isEqualTo("COLLECTING");
        verify(store, never()).advance(any(), anyInt(), any());
    }

    @Test @DisplayName("#19 a rising report rate holds the Reel for moderation before any further stage")
    void reportRateHolds() {
        var d = service.evaluate(pool(1, 100, 100, 70, 3, 0), new HashMap<>());     // 3% reports, great completion
        assertThat(d.verdict()).isEqualTo(Verdict.HOLD);
        verify(store).hold(reel, "REPORT_RATE");
        verify(store, never()).advance(any(), anyInt(), any());
    }

    @Test @DisplayName("#19 a rising hide rate also holds")
    void hideRateHolds() {
        assertThat(service.evaluate(pool(2, 1000, 900, 600, 0, 120), new HashMap<>()).verdict()).isEqualTo(Verdict.HOLD);
        verify(store).hold(reel, "HIDE_RATE");
    }

    @Test @DisplayName("stage 3 → BROAD runs the integrity check: mostly brand-new accounts are held, not promoted")
    void integrityBeforeBroad() {
        when(store.youngAccountShare(reel)).thenReturn(new double[]{9000, 7000});
        when(store.maxViewsByOneAccount(reel)).thenReturn(3L);
        var d = service.evaluate(pool(3, 10_000, 9_000, 6_000, 0, 0), new HashMap<>());
        assertThat(d.verdict()).isEqualTo(Verdict.HOLD);
        verify(store).hold(reel, "INTEGRITY_YOUNG_ACCOUNTS");
        verify(store, never()).advance(any(), anyInt(), any());
    }

    @Test @DisplayName("stage 3 → BROAD proceeds when the audience is organic")
    void organicAdvancesToBroad() {
        when(store.youngAccountShare(reel)).thenReturn(new double[]{9000, 300});
        when(store.maxViewsByOneAccount(reel)).thenReturn(3L);
        assertThat(service.evaluate(pool(3, 10_000, 9_000, 6_000, 0, 0), new HashMap<>()).verdict()).isEqualTo(Verdict.ADVANCE);
        verify(store).advance(eq(reel), eq(4), any());
    }

    @Test @DisplayName("moderator hold / release only act on Reels that are in a pool")
    void adminActions() {
        when(store.pool(reel)).thenReturn(java.util.Optional.of(pool(1, 0, 0, 0, 0, 0)));
        assertThat(service.hold(reel, "needs review")).isTrue();
        verify(store).hold(reel, "needs review");
        assertThat(service.release(reel)).isTrue();
        when(store.pool(reel)).thenReturn(java.util.Optional.empty());
        assertThat(service.hold(reel, null)).isFalse();
    }
}
