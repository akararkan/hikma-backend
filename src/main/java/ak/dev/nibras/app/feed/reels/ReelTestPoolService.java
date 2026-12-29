package ak.dev.nibras.app.feed.reels;

import ak.dev.nibras.app.feed.config.FeedProperties;
import ak.dev.nibras.app.feed.core.ReelRanker;
import ak.dev.nibras.app.feed.core.TestPoolPolicy;
import ak.dev.nibras.app.feed.core.TestPoolPolicy.Decision;
import ak.dev.nibras.app.feed.core.TestPoolPolicy.Verdict;
import ak.dev.nibras.app.feed.reels.ReelCatalog.ReelMeta;
import ak.dev.nibras.app.post.cassandra.entity.ReelsByDayEntity;
import ak.dev.nibras.app.post.cassandra.repository.ReelsByDayRepository;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.*;

/**
 * The staged ramp for new Reels (spec §14.6): enrolment, promotion, holds.
 *
 * <ul>
 *   <li><b>Stage 0 — safety.</b> A Reel is only enrolled once its post is PUBLISHED, which already implies the
 *       automated moderation / copyright / duplicate checks cleared it (held posts are {@code PENDING_REVIEW});
 *       it therefore enters at stage 1 (SEED) with its guaranteed minimum test audience.</li>
 *   <li><b>Promotion</b> happens when the <i>lower confidence bound</i> of a quality metric beats the Reel's own
 *       cohort baseline ({@link TestPoolPolicy#decide}), never by raw counts.</li>
 *   <li><b>Holds</b>: a rising report or hide rate parks the Reel ({@code held_reason}); a held Reel is not served to
 *       anyone until a moderator releases it. Before BROAD an integrity check ({@link IntegrityCheck}) runs.</li>
 * </ul>
 * The sweep runs every minute under a Redis lock so several instances never double-promote. No moderation case is
 * opened automatically — the platform has no service API for system-raised reports that fits — so a hold is surfaced
 * in the admin list ({@code GET /api/v1/admin/reels/test-pools?held=true}) and in the log.
 */
@Slf4j
@Service
public class ReelTestPoolService {

    private static final String LOCK = "lock:reels:testpool";

    private final ReelStore store;
    private final ReelCatalog catalog;
    private final ReelsByDayRepository reelsByDay;
    private final FeedProperties props;
    private final StringRedisTemplate redis;
    private final MeterRegistry meters;

    public ReelTestPoolService(ReelStore store, ReelCatalog catalog, ReelsByDayRepository reelsByDay,
                               FeedProperties props, StringRedisTemplate redis, MeterRegistry meters) {
        this.store = store; this.catalog = catalog; this.reelsByDay = reelsByDay; this.props = props;
        this.redis = redis; this.meters = meters;
    }

    @Scheduled(initialDelayString = "${app.feed.reels.sweep-initial-ms:45000}",
               fixedDelayString = "${app.feed.reels.sweep-ms:60000}")
    public void sweep() {
        if (!lock()) return;
        try {
            int enrolled = enrollNew();
            int[] r = evaluateAll();
            if (enrolled + r[0] + r[1] > 0) {
                log.info("[REELS-POOL] enrolled={} advanced={} held={}", enrolled, r[0], r[1]);
            }
        } catch (Exception e) {
            log.warn("[REELS-POOL] sweep failed: {}", e.getMessage());
        }
    }

    private boolean lock() {
        try {
            Boolean ok = redis.opsForValue().setIfAbsent(LOCK, "1", Duration.ofSeconds(55));
            return ok == null || ok;
        } catch (Exception e) {
            return true;       // no Redis: single-instance dev setups still work
        }
    }

    /** Enrol PUBLISHED Reels of the last two UTC days that have no pool row yet. @return how many were enrolled */
    public int enrollNew() {
        LocalDate today = LocalDate.now(ZoneOffset.UTC);
        Instant cutoff = Instant.now().minus(2, ChronoUnit.DAYS);
        Map<UUID, ReelsByDayEntity> recent = new LinkedHashMap<>();
        for (int d = 0; d < 2; d++) {
            try {
                for (ReelsByDayEntity e : reelsByDay.firstPage(today.minusDays(d).toString(), 300)) {
                    if (e.getCreatedAt() != null && e.getCreatedAt().isAfter(cutoff)) recent.put(e.getPostId(), e);
                }
            } catch (Exception ex) { log.debug("[REELS-POOL] bucket read failed: {}", ex.getMessage()); }
        }
        if (recent.isEmpty()) return 0;
        Set<UUID> known = store.pools(recent.keySet()).keySet();
        List<UUID> fresh = recent.keySet().stream().filter(i -> !known.contains(i)).toList();
        if (fresh.isEmpty()) return 0;
        int n = 0;
        for (ReelMeta m : catalog.load(fresh).values()) {
            if (!published(m)) continue;                          // stage 0: not cleared yet → not enrolled
            if (store.enroll(m.id(), m.creatorId(), m.bucket(), m.language(), m.topicId(), Instant.now())) n++;
        }
        meters.counter("feed.reels.pool.enrolled").increment(n);
        return n;
    }

    static boolean published(ReelMeta m) {
        return m.status() == null || "PUBLISHED".equalsIgnoreCase(m.status());
    }

    /** @return {advanced, held} */
    public int[] evaluateAll() {
        int advanced = 0, held = 0;
        Map<String, ReelRanker.Baseline> baselines = new HashMap<>();
        for (ReelStore.PoolRow p : store.activePools(500)) {
            try {
                Decision d = evaluate(p, baselines);
                if (d.verdict() == Verdict.ADVANCE) advanced++;
                else if (d.verdict() == Verdict.HOLD) held++;
            } catch (Exception e) {
                log.debug("[REELS-POOL] evaluate {} failed: {}", p.reelId(), e.getMessage());
            }
        }
        return new int[]{advanced, held};
    }

    /** Re-evaluate one Reel immediately (used when a report arrives). */
    public Decision evaluateNow(UUID reelId) {
        return store.pool(reelId).filter(p -> !p.held()).map(p -> evaluate(p, new HashMap<>())).orElse(null);
    }

    Decision evaluate(ReelStore.PoolRow p, Map<String, ReelRanker.Baseline> baselines) {
        String key = p.durationBucket() + "|" + p.language() + "|" + p.topicId();
        ReelRanker.Baseline base = baselines.computeIfAbsent(key,
                k -> store.cohortBaseline(p.durationBucket(), p.language(), p.topicId()));
        Decision d = TestPoolPolicy.decide(p.counters(), base, props);
        store.saveRates(p.reelId(), d.completionLcb(), d.shareRate(), d.hideRate());

        if (d.verdict() == Verdict.HOLD) {
            store.hold(p.reelId(), d.reason());
            meters.counter("feed.reels.pool.held", "reason", d.reason()).increment();
            log.warn("[REELS-POOL] reel {} held at stage {}: {}", p.reelId(), p.stage(), d.reason());
            return d;
        }
        if (d.verdict() == Verdict.ADVANCE) {
            if (d.nextStage() >= TestPoolPolicy.BROAD) {          // integrity check before large distribution
                double[] young = store.youngAccountShare(p.reelId());
                String reason = IntegrityCheck.coordinated(young[0], young[1], store.maxViewsByOneAccount(p.reelId()));
                if (reason != null) {
                    store.hold(p.reelId(), reason);
                    log.warn("[REELS-POOL] reel {} held before BROAD: {}", p.reelId(), reason);
                    return new Decision(Verdict.HOLD, p.stage(), reason, d.completionLcb(), d.shareRate(), d.hideRate());
                }
            }
            store.advance(p.reelId(), d.nextStage(), Instant.now());
            meters.counter("feed.reels.pool.advanced", "stage", String.valueOf(d.nextStage())).increment();
            log.info("[REELS-POOL] reel {} advanced to stage {} ({})", p.reelId(), d.nextStage(), d.reason());
        }
        return d;
    }

    // ── moderator actions ────────────────────────────────────────────────────

    public boolean hold(UUID reelId, String reason) {
        if (store.pool(reelId).isEmpty()) return false;
        store.hold(reelId, reason == null || reason.isBlank() ? "MANUAL" : reason);
        return true;
    }

    public boolean release(UUID reelId) {
        if (store.pool(reelId).isEmpty()) return false;
        store.release(reelId);
        return true;
    }
}
