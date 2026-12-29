package ak.dev.nibras.app.moderation.safety;

import ak.dev.nibras.app.moderation.client.InferenceUnavailableException;
import ak.dev.nibras.app.moderation.image.ImageUnscorableException;
import ak.dev.nibras.app.moderation.safety.MediaModerationStore.ResultRow;
import ak.dev.nibras.app.moderation.safety.MediaModerationStore.Row;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.stream.Stream;

/**
 * The worker's whole decision path for one asset (spec §5 ordering):
 *
 * <pre>
 * load stored bytes → first model (cheap) → ExecutionPlanner → ShieldGemma 2 (cache → call) → persist scores
 *   → FusionPolicyEvaluator (pure) → state + human queue + metrics
 * </pre>
 *
 * <b>Failure never approves.</b> Model down under {@code HOLD} → {@link SafetyRetryException} (item stays PENDING /
 * hidden, retried with back-off, then DLQ → {@link #onExhausted} files a review case). Under {@code OPENNSFW_ONLY}
 * the fusion runs without the second opinion and the evaluator itself turns a required-but-missing answer into
 * REVIEW_REQUIRED. An undecodable file is REVIEW_REQUIRED, never skipped.
 *
 * <p><b>SHADOW is a dry run:</b> scores and the would-be decision are stored (state included, so the stats show what
 * enforcement <i>would</i> do), but nothing is hidden, no case is filed, nothing is deleted.</p>
 */
@Slf4j
@Service
public class SafetyScanService {

    public enum Result { DONE, SKIPPED }

    /**
     * What one evaluation produced, BEFORE anything is applied. {@link #scan} applies it (the second-opinion layer's own
     * semantics); the quarantine workflow applies it with its own state machine. {@code firstModelFailed} = the first
     * model could not answer and nothing else produced a score — a scan failure, not a verdict.
     */
    public record ScanOutcome(Row row, ExecutionPlan plan, FusionDecision decision, Map<Category, Double> sg2Scores, Double firstScore,
                          String modelVersion, Map<String, Object> coverage, boolean firstModelFailed) {}

    private static final Set<Category> ALL = EnumSet.allOf(Category.class);

    private final ShieldGemmaProperties props;
    private final FusionProperties fusionProps;
    private final ShieldGemmaClient sg2;
    private final FirstModelClassifier first;
    private final MediaModerationStore store;
    private final SafetyMediaSource source;
    private final FrameExtractor extractor;
    private final SafetyReviewService review;
    private final MediaHoldService holds;
    private final MeterRegistry meters;
    private final com.fasterxml.jackson.databind.ObjectMapper mapper;

    public SafetyScanService(ShieldGemmaProperties props, FusionProperties fusionProps, ShieldGemmaClient sg2,
                             FirstModelClassifier first, MediaModerationStore store, SafetyMediaSource source,
                             FrameExtractor extractor, SafetyReviewService review, MediaHoldService holds, MeterRegistry meters,
                             com.fasterxml.jackson.databind.ObjectMapper mapper) {
        this.mapper = mapper;
        this.props = props; this.fusionProps = fusionProps; this.sg2 = sg2; this.first = first; this.store = store;
        this.source = source; this.extractor = extractor; this.review = review; this.holds = holds; this.meters = meters;
    }

    public Result scan(SafetyScanMessage m) {
        if (!props.active()) return Result.SKIPPED;
        Row row = store.find(m.assetId()).orElse(null);
        if (row == null) return Result.SKIPPED;
        if (!m.recheck() && row.scannedAt() != null) return Result.SKIPPED;   // duplicate delivery: already done
        FusionConfig cfg = fusionProps.toConfig();
        long t0 = System.nanoTime();
        try {
            ScanOutcome o = "VIDEO".equals(row.kind()) ? scanVideo(row, cfg, false) : scanImage(row, cfg, m.recheck());
            apply(row, o.plan(), o.decision(), o.sg2Scores(), o.firstScore(), o.modelVersion(), o.coverage());
        } finally {
            meters.timer("safety.scan.latency", "kind", row.kind()).record(java.time.Duration.ofNanos(System.nanoTime() - t0));
        }
        return Result.DONE;
    }

    /**
     * Runs the models and fusion for one asset and RETURNS the decision without applying it (no state change, no case,
     * no hold change). The quarantine workflow's entry point. Works even when the second model is disabled: then the first
     * model is the whole opinion (videos are scanned densely with it). {@code SafetyRetryException} still means "retry".
     */
    public ScanOutcome evaluate(Row row, boolean recheck) {
        FusionConfig cfg = fusionProps.toConfig();
        return "VIDEO".equals(row.kind()) ? scanVideo(row, cfg, true) : scanImage(row, cfg, recheck);
    }

    // ═════════════════════════════════════════════════════════════════════
    //  Images
    // ═════════════════════════════════════════════════════════════════════

    private ScanOutcome scanImage(Row row, FusionConfig cfg, boolean recheck) {
        UUID id = row.assetId();
        byte[] bytes;
        try {
            bytes = source.loadImage(id);
        } catch (SourceNotReadyException e) {
            store.bumpAttempts(id, e.getMessage());
            throw new SafetyRetryException(e.getMessage(), 0, e);
        }
        ImageInput img = ImageInput.of(bytes, "image");

        Double firstScore = row.firstModelScore();
        String firstVersion = first.modelVersion();
        boolean firstFailed = false;
        if (firstScore == null || recheck) {
            try {
                ClassifierResult fr = first.classifyImage(img, Set.of(Category.SEXUAL));
                firstScore = fr.scores().get(Category.SEXUAL);
                firstVersion = fr.modelVersion();
                store.replaceResults(id, FirstModelClassifier.NAME, List.of(new ResultRow(FirstModelClassifier.NAME, fr.modelVersion(), null,
                        Category.SEXUAL, firstScore, null, img.sha256(), "prescaled", (int) fr.durationMs())));
            } catch (InferenceUnavailableException | ImageUnscorableException e) {
                log.debug("[SAFETY] first model unavailable for {}: {}", id, e.getMessage());   // null score → fusion fails closed
                firstFailed = e instanceof InferenceUnavailableException;
            }
        } else {
            store.replaceResults(id, FirstModelClassifier.NAME, List.of(new ResultRow(FirstModelClassifier.NAME, firstVersion, null,
                    Category.SEXUAL, firstScore, null, img.sha256(), "from-upload-gate", null)));
        }

        Band fb = firstScore == null ? null : cfg.firstThresholds(row.surface()).band(firstScore);
        ExecutionPlan plan = ExecutionPlanner.plan(props.getMode(), row.surface(), fb, row.reported(),
                ThreadLocalRandom.current().nextDouble(), props);
        if (!props.active()) plan = new ExecutionPlan(false, false, true, false, "SG2_DISABLED");   // workflow without a second model
        store.setPlan(id, plan, firstScore);

        Map<Category, Double> scores = null;
        boolean unscorable = false;
        if (plan.runSg2()) {
            var cached = props.getCache().isEnabled() && sg2.identity().known()
                    ? store.cachedScores(img.sha256(), ShieldGemmaClient.NAME, sg2.identity().revision(), sg2.identity().policyHash(),
                            props.getCache().getTtlHours())
                    : java.util.Optional.<Map<Category, Double>>empty();
            if (cached.isPresent()) {
                scores = cached.get();
                meters.counter("safety.cache", "result", "hit").increment();
                persistSg2(id, scores, sg2.identity(), img.sha256(), null, null, 0);
            } else {
                meters.counter("safety.cache", "result", "miss").increment();
                try {
                    ClassifierResult res = sg2.classifyImage(img, ALL);
                    scores = res.scores();
                    persistSg2(id, scores, new ShieldGemmaClient.Identity(res.modelName(), res.modelVersion(), res.policyHash()),
                            img.sha256(), null, "prescaled-" + props.getPrescaleMaxDim(), (int) res.durationMs());
                } catch (ImageUnscorableException e) {
                    unscorable = true;
                    meters.counter("safety.unscorable").increment();
                } catch (InferenceUnavailableException down) {
                    scores = onDown(row, down);      // throws under HOLD
                }
            }
        }
        boolean required = plan.sg2Required() || unscorable;
        FusionDecision d = FusionPolicyEvaluator.evaluate(FusionInput.image(row.surface(), firstScore, scores, required), cfg);
        return new ScanOutcome(row, plan, d, scores, firstScore, versionLabel(firstVersion),
                Map.of("kind", "image", "unscorable", unscorable), firstFailed && firstScore == null);
    }

    // ═════════════════════════════════════════════════════════════════════
    //  Videos (spec §7)
    // ═════════════════════════════════════════════════════════════════════

    private ScanOutcome scanVideo(Row row, FusionConfig cfg, boolean workflow) {
        UUID id = row.assetId();
        ShieldGemmaProperties.Video vc = props.getVideo();
        Double posterFirst = row.firstModelScore();
        Band fb0 = posterFirst == null ? null : cfg.firstThresholds(row.surface()).band(posterFirst);
        ExecutionPlan plan = ExecutionPlanner.plan(props.getMode(), row.surface(), fb0, row.reported(),
                ThreadLocalRandom.current().nextDouble(), props);
        if (!props.active()) plan = new ExecutionPlan(false, false, true, false, "SG2_DISABLED");   // workflow without a second model
        store.setPlan(id, plan, posterFirst);

        if (!plan.runSg2() && !workflow) {
            FusionDecision d = FusionPolicyEvaluator.evaluate(FusionInput.image(row.surface(), posterFirst, null, false), cfg);
            return new ScanOutcome(row, plan, d, null, posterFirst, versionLabel(first.modelVersion()), Map.of("kind", "video", "frames", 0), false);
        }

        Path work = null;
        try {
            work = Files.createTempDirectory("safety-video-");
            Path video = source.downloadVideo(id, work);
            long dur = extractor.durationMs(video, 20);
            if (dur <= 0) {
                // Cannot even measure it: never approve what cannot be inspected.
                FusionDecision d = FusionPolicyEvaluator.evaluate(FusionInput.image(row.surface(), posterFirst, null, true), cfg);
                return new ScanOutcome(row, plan, d, null, posterFirst, versionLabel(first.modelVersion()), Map.of("kind", "video", "unreadable", true), false);
            }

            // Pass 1 — the first model is the cheap dense scanner: score a denser grid of frames.
            List<FrameSelector.Sample> series = new ArrayList<>();
            List<Long> grid = new ArrayList<>();
            long step = Math.max(250, Math.round(vc.getCoverageIntervalSec() * 1000 / 2));
            for (long t = step / 2; t < dur && grid.size() < vc.getMaxFrames() * 2; t += step) grid.add(t);
            Double firstMax = posterFirst;
            try (FrameExtractor.FrameSet fs = extractor.extract(video, grid, work, vc.getFrameMaxDim(), vc.getFfmpegTimeoutSec())) {
                for (FrameExtractor.Frame f : fs.frames()) {
                    try {
                        double s = first.classifyImage(ImageInput.of(f.read(), "f"), Set.of(Category.SEXUAL)).scores().get(Category.SEXUAL);
                        series.add(new FrameSelector.Sample(f.tMs(), s));
                        firstMax = firstMax == null ? s : Math.max(firstMax, s);
                    } catch (InferenceUnavailableException | ImageUnscorableException e) {
                        break;   // first model down: the series stays partial; the evaluator fails closed on a null first score only if nothing was scored
                    }
                }
            }
            if (!plan.runSg2()) {
                // Quarantine workflow with no second model: the first model is the whole opinion. Key scenes join its dense pass.
                if (vc.isSceneChange()) {
                    List<Long> extra = new ArrayList<>();
                    for (Long t : extractor.sceneChanges(video, 0.4, vc.getFfmpegTimeoutSec() * 2)) {
                        if (extra.size() >= vc.getMaxFrames()) break;
                        extra.add(t);
                    }
                    if (!extra.isEmpty()) {
                        try (FrameExtractor.FrameSet fs = extractor.extract(video, extra, work, vc.getFrameMaxDim(), vc.getFfmpegTimeoutSec())) {
                            for (FrameExtractor.Frame f : fs.frames()) {
                                try {
                                    double sc = first.classifyImage(ImageInput.of(f.read(), "scene"), Set.of(Category.SEXUAL)).scores().get(Category.SEXUAL);
                                    series.add(new FrameSelector.Sample(f.tMs(), sc));
                                    firstMax = firstMax == null ? sc : Math.max(firstMax, sc);
                                } catch (InferenceUnavailableException | ImageUnscorableException e) {
                                    break;
                                }
                            }
                        }
                    }
                }
                boolean none = series.isEmpty() && posterFirst == null;
                List<ResultRow> firstRows = new ArrayList<>();
                for (FrameSelector.Sample sm : series) {
                    firstRows.add(new ResultRow(FirstModelClassifier.NAME, first.modelVersion(), null, Category.SEXUAL, sm.score(), sm.tMs(), null, "video-frame", null));
                }
                if (!firstRows.isEmpty()) store.replaceResults(id, FirstModelClassifier.NAME, firstRows);
                FusionDecision d = FusionPolicyEvaluator.evaluate(FusionInput.image(row.surface(), firstMax, null, none), cfg);
                Map<String, Object> cov = new HashMap<>();
                cov.put("kind", "video");
                cov.put("durationMs", dur);
                cov.put("framesEvaluated", series.size());
                cov.put("complete", !none);
                cov.put("firstModelOnly", true);
                cov.put("timestampsMs", series.stream().map(FrameSelector.Sample::tMs).sorted().toList());
                return new ScanOutcome(row, plan, d, null, firstMax, versionLabel(first.modelVersion()), cov, none);
            }
            List<Long> scenes = vc.isSceneChange() ? extractor.sceneChanges(video, 0.4, vc.getFfmpegTimeoutSec() * 2) : List.of();
            List<FrameSelector.Pick> picks = FrameSelector.select(dur, series, null, scenes, vc, cfg.firstThresholds(row.surface()).uncertain());

            // Pass 2 — the bounded set goes to ShieldGemma 2, inside a wall-clock budget.
            long deadline = System.nanoTime() + vc.getTimeBudgetSec() * 1_000_000_000L;
            List<VideoAggregator.FrameScores> evaluated = new ArrayList<>();
            List<ResultRow> rows = new ArrayList<>();
            int planned = picks.size(), skipped = 0;
            boolean unscorable = false;
            Map<Category, Double> sustained = null, peak = null;
            ShieldGemmaClient.Identity identity = sg2.identity();
            List<FrameSelector.Pick> order = new ArrayList<>(picks);
            order.sort(Comparator.comparingInt((FrameSelector.Pick p) -> p.reason().ordinal()).thenComparingLong(FrameSelector.Pick::tMs));
            Map<Long, FrameSelector.Pick> byT = new HashMap<>();
            order.forEach(p -> byT.put(p.tMs(), p));
            try (FrameExtractor.FrameSet fs = extractor.extract(video, order.stream().map(FrameSelector.Pick::tMs).toList(), work,
                    vc.getFrameMaxDim(), vc.getFfmpegTimeoutSec())) {
                List<FrameExtractor.Frame> frames = new ArrayList<>(fs.frames());
                skipped += planned - frames.size();        // frames ffmpeg could not produce count as skipped coverage
                int chunk = Math.max(1, props.getMaxImagesPerRequest());
                for (int i = 0; i < frames.size(); i += chunk) {
                    if (System.nanoTime() > deadline) { skipped += frames.size() - i; break; }
                    List<FrameExtractor.Frame> part = frames.subList(i, Math.min(frames.size(), i + chunk));
                    List<ImageInput> inputs = new ArrayList<>();
                    for (FrameExtractor.Frame f : part) inputs.add(ImageInput.of(f.read(), "frame@" + f.tMs()));
                    try {
                        List<ClassifierResult> res = sg2.classifyImages(inputs, ALL);
                        for (int k = 0; k < part.size(); k++) {
                            ClassifierResult r = res.get(k);
                            identity = new ShieldGemmaClient.Identity(r.modelName(), r.modelVersion(), r.policyHash());
                            evaluated.add(new VideoAggregator.FrameScores(part.get(k).tMs(), r.scores()));
                            for (Map.Entry<Category, Double> e : r.scores().entrySet()) {
                                rows.add(new ResultRow(ShieldGemmaClient.NAME, r.modelVersion(), r.policyHash(), e.getKey(), e.getValue(),
                                        part.get(k).tMs(), inputs.get(k).sha256(), "frame-" + vc.getFrameMaxDim(), (int) r.durationMs()));
                            }
                        }
                    } catch (ImageUnscorableException e) {
                        unscorable = true;
                        skipped += part.size();
                    } catch (InferenceUnavailableException down) {
                        Map<Category, Double> none = onDown(row, down);   // throws under HOLD
                        if (none == null) { evaluated.clear(); rows.clear(); skipped = planned; break; }
                    }
                }
            }
            if (!evaluated.isEmpty()) {
                VideoAggregator.Aggregate agg = VideoAggregator.aggregate(evaluated, vc.getSustainedFrames());
                sustained = agg.sustained();
                peak = agg.peak();
                store.replaceResults(id, ShieldGemmaClient.NAME, rows);
            }
            boolean complete = skipped == 0 && !unscorable;
            long gap = FrameSelector.maxGapMs(picks, dur);
            Map<String, Object> coverage = new HashMap<>();
            coverage.put("kind", "video");
            coverage.put("durationMs", dur);
            coverage.put("framesPlanned", planned);
            coverage.put("framesEvaluated", evaluated.size());
            coverage.put("framesSkipped", skipped);
            coverage.put("complete", complete);
            coverage.put("minDetectableEventMs", gap);
            coverage.put("sustainedFrames", vc.getSustainedFrames());
            coverage.put("timestampsMs", evaluated.stream().map(VideoAggregator.FrameScores::tMs).sorted().toList());
            if (!first.categories().isEmpty() && firstMax != null) {
                store.replaceResults(id, FirstModelClassifier.NAME, List.of(new ResultRow(FirstModelClassifier.NAME, first.modelVersion(),
                        null, Category.SEXUAL, firstMax, null, null, "video-max-of-" + series.size() + "-frames", null)));
            }
            // No frame scored at all = no coverage whatsoever: never let the first model alone approve that.
            boolean required = plan.sg2Required() || unscorable || evaluated.isEmpty();
            FusionInput in = new FusionInput(row.surface(), firstMax, sustained, peak, required, complete);
            FusionDecision d = FusionPolicyEvaluator.evaluate(in, cfg);
            return new ScanOutcome(row, plan, d, sustained, firstMax, versionLabel(first.modelVersion()), coverage, false);
        } catch (SourceNotReadyException e) {
            store.bumpAttempts(id, e.getMessage());
            throw new SafetyRetryException(e.getMessage(), 0, e);
        } catch (IOException e) {
            store.bumpAttempts(id, e.getMessage());
            throw new SafetyRetryException("video scan I/O: " + e.getMessage(), 0, e);
        } finally {
            deleteTree(work);   // extracted frames and the video copy never outlive the scan
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    //  Re-evaluation from stored scores — NO model calls (spec §8, §9)
    // ═════════════════════════════════════════════════════════════════════

    /** Outcome of {@link #reevaluate}: the new decision and whether it was applied (a human's verdict is never overridden). */
    public record Reevaluation(FusionDecision decision, boolean applied, String note) {}

    public Reevaluation reevaluate(UUID assetId) {
        Row row = store.find(assetId).orElseThrow(() -> new IllegalArgumentException("unknown asset " + assetId));
        FusionConfig cfg = fusionProps.toConfig();
        List<ResultRow> rs = store.results(assetId);
        Double firstScore = rs.stream().filter(r -> FirstModelClassifier.NAME.equals(r.modelName()) && r.category() == Category.SEXUAL)
                .map(ResultRow::score).max(Double::compare).orElse(row.firstModelScore());
        List<ResultRow> sgRows = rs.stream().filter(r -> ShieldGemmaClient.NAME.equals(r.modelName())).toList();
        Map<Category, Double> sustained = null, peak = null;
        if (!sgRows.isEmpty()) {
            Map<Long, Map<Category, Double>> byFrame = new java.util.TreeMap<>();
            for (ResultRow r : sgRows) byFrame.computeIfAbsent(r.frameTMs() == null ? -1L : r.frameTMs(), k -> new EnumMap<>(Category.class)).put(r.category(), r.score());
            VideoAggregator.Aggregate agg = VideoAggregator.aggregate(byFrame.entrySet().stream()
                    .map(e -> new VideoAggregator.FrameScores(e.getKey(), e.getValue())).toList(), props.getVideo().getSustainedFrames());
            sustained = agg.sustained();
            peak = agg.peak();
        }
        boolean required = false, complete = true;
        try {
            if (row.executionPlan() != null) required = mapper.readTree(row.executionPlan()).path("sg2Required").asBoolean(false);
            if (row.coverage() != null) complete = mapper.readTree(row.coverage()).path("complete").asBoolean(true);
        } catch (IOException ignored) { /* keep defaults */ }
        FusionDecision d = FusionPolicyEvaluator.evaluate(new FusionInput(row.surface(), firstScore, sustained, peak, required, complete), cfg);
        boolean human = row.decidedBy() != null && !"system".equals(row.decidedBy());
        if (human) return new Reevaluation(d, false, "a human decision stands; not overridden");
        ExecutionPlan plan = new ExecutionPlan(true, required, props.getMode().enforcing(), false, "REEVALUATE");
        apply(row, plan, d, sustained, firstScore, versionLabel(first.modelVersion()), Map.of("reevaluated", true));
        meters.counter("safety.reevaluated").increment();
        return new Reevaluation(d, true, null);
    }

    // ═════════════════════════════════════════════════════════════════════

    /** Degraded handling (spec §5.4). Returns null scores under OPENNSFW_ONLY; throws a retry under HOLD. */
    private Map<Category, Double> onDown(Row row, InferenceUnavailableException down) {
        store.bumpAttempts(row.assetId(), down.getMessage());
        meters.counter("safety.sg2.unavailable", "degraded", props.getDegradedMode().name()).increment();
        if (props.getDegradedMode() == DegradedMode.OPENNSFW_ONLY) return null;
        int retryAfter = down instanceof ShieldGemmaUnavailableException s ? s.retryAfterSeconds() : 0;
        throw new SafetyRetryException("ShieldGemma unavailable: " + down.getMessage(), retryAfter, down);
    }

    private void persistSg2(UUID id, Map<Category, Double> scores, ShieldGemmaClient.Identity ident, String sha, Long t, String pre, int ms) {
        List<ResultRow> rows = new ArrayList<>();
        for (Map.Entry<Category, Double> e : scores.entrySet()) {
            rows.add(new ResultRow(ShieldGemmaClient.NAME, ident.revision() == null ? "unknown" : ident.revision(),
                    ident.policyHash(), e.getKey(), e.getValue(), t, sha, pre, ms));
        }
        store.replaceResults(id, ShieldGemmaClient.NAME, rows);
    }

    private void apply(Row row, ExecutionPlan plan, FusionDecision d, Map<Category, Double> sg2Scores, Double firstScore,
                       String modelVersion, Map<String, Object> coverage) {
        boolean enforcing = props.getMode().enforcing();
        String state = switch (d.outcome()) {
            case APPROVED -> MediaModerationStore.APPROVED;
            case REVIEW_REQUIRED -> MediaModerationStore.HELD;
            case REJECTED -> MediaModerationStore.REJECTED;
        };
        UUID caseId = null;
        if (enforcing && !d.approved()) {
            caseId = review.fileCase(row.assetId(), row.ownerId(), "media:" + row.assetId(), d, sg2Scores, firstScore, modelVersion);
        }
        store.markScanned(row.assetId(), state, d, coverage, caseId, "system", enforcing);
        holds.invalidate(row.assetId());
        meters.counter("safety.decision", "outcome", d.outcome().name(), "surface", row.surface(),
                "mode", props.getMode().name(), "rule", d.ruleFired().length() > 40 ? d.ruleFired().substring(0, 40) : d.ruleFired()).increment();
        if (d.modelsAgree() != null) meters.counter("safety.agreement", "agree", String.valueOf(d.modelsAgree())).increment();
        if (!enforcing && !d.approved()) meters.counter("safety.shadow.would_hold", "surface", row.surface()).increment();
        log.info("[SAFETY] {} {} → {} ({}), mode={}, plan={}", row.kind(), row.assetId(), d.outcome(), d.ruleFired(), props.getMode(), plan.reason());
    }

    /**
     * Retries exhausted (model never answered): enforcing modes keep the item OUT of public view and hand it to a
     * human — a failure must never become an approval. SHADOW only records the error.
     */
    public void onExhausted(UUID assetId, String reason) {
        meters.counter("safety.scan.exhausted").increment();
        Row row = store.find(assetId).orElse(null);
        if (row == null) return;
        store.bumpAttempts(assetId, "exhausted: " + reason);
        if (!props.getMode().enforcing()) return;
        FusionConfig cfg = fusionProps.toConfig();
        FusionDecision d = new FusionDecision(Outcome.REVIEW_REQUIRED, ReviewPriority.NORMAL, List.of(), List.of(Category.SEXUAL), null, false,
                "SCAN_EXHAUSTED", List.of("SCAN_EXHAUSTED:" + reason), cfg.version());
        UUID caseId = review.fileCase(assetId, row.ownerId(), "media:" + assetId, d, null, row.firstModelScore(), versionLabel(first.modelVersion()));
        store.markScanned(assetId, MediaModerationStore.HELD, d, Map.of("exhausted", true), caseId, "system", true);
        holds.invalidate(assetId);
    }

    private static String versionLabel(String firstVersion) { return "first:" + (firstVersion == null ? "unknown" : firstVersion); }

    private static void deleteTree(Path dir) {
        if (dir == null) return;
        try (Stream<Path> s = Files.walk(dir)) {
            s.sorted(Comparator.reverseOrder()).forEach(p -> { try { Files.deleteIfExists(p); } catch (IOException ignored) { } });
        } catch (IOException ignored) { /* best effort */ }
    }
}
