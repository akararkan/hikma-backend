package ak.dev.nibras.app.create.job;

import ak.dev.nibras.app.create.CreateProperties;

import java.util.List;

/**
 * Progress math (spec §5.4, docs/create/CREATE_FLOW.md §2.1): overall progress is the sum of the phases, each worth its
 * configured weight, weighted by data size across items. Pure and deterministic; the server keeps the result monotonic.
 *
 * <p>Honesty rules: a phase counts as complete only once the job has really moved past it; confirmed bytes are the ones
 * the server acknowledged. There is no ETA on the server (the client smooths its own).</p>
 */
public final class ProgressMath {

    private ProgressMath() { }

    /** @param compressPct the client's reported compression progress for this item (0..100) */
    public record ItemProgress(boolean video, long bytesTotal, long bytesConfirmed, int compressPct, boolean ready) { }

    /** The phase a state belongs to for the math; PAUSED and FAILED jobs are frozen in the phase they stopped in. */
    private static int phaseIndex(JobState s) {
        return switch (s) {
            case DRAFT -> -1;
            case PREPARING -> 0;
            case COMPRESSING -> 1;
            case UPLOADING -> 2;
            case PROCESSING -> 3;
            case MODERATION_PENDING, PUBLISHED -> 4;
            default -> -1;
        };
    }

    /**
     * @param state       the job's state; for PAUSED / FAILED_RETRYABLE pass the state it stopped in
     * @param items       the job's items (may be empty: a text-only post)
     * @return 0..100
     */
    public static int overall(JobState state, List<ItemProgress> items, CreateProperties.Progress cfg) {
        if (state == JobState.PUBLISHED) return 100;
        int at = phaseIndex(state);
        if (at < 0) return 0;
        boolean video = items.stream().anyMatch(ItemProgress::video);
        CreateProperties.Weights w = video ? cfg.getVideo() : cfg.getImages();
        double total = 0;
        total += w.getPreparing() * completion(0, at, preparing());
        total += w.getCompressing() * completion(1, at, compressing(items));
        total += w.getUploading() * completion(2, at, uploading(items));
        total += w.getProcessing() * completion(3, at, processing(items));
        return clamp((int) Math.round(total));
    }

    /** Fraction of a phase that is done: 1 once the job is past it, the live fraction while in it, 0 before it. */
    private static double completion(int phase, int at, double live) {
        if (at > phase) return 1.0;
        if (at < phase) return 0.0;
        return Math.min(1.0, Math.max(0.0, live));
    }

    private static double preparing() { return 0.0; }

    private static double compressing(List<ItemProgress> items) {
        return weighted(items, i -> i.compressPct() / 100.0);
    }

    private static double uploading(List<ItemProgress> items) {
        if (items.isEmpty()) return 0.0;
        long total = 0, done = 0;
        boolean allKnown = true;
        for (ItemProgress i : items) {
            if (i.bytesTotal() <= 0) { allKnown = false; break; }
            total += i.bytesTotal();
            done += Math.min(i.bytesConfirmed(), i.bytesTotal());
        }
        if (!allKnown || total <= 0) return weighted(items, i -> i.bytesConfirmed() > 0 ? 1.0 : 0.0);
        return (double) done / total;
    }

    private static double processing(List<ItemProgress> items) {
        if (items.isEmpty()) return 0.0;
        return items.stream().filter(ItemProgress::ready).count() / (double) items.size();
    }

    /** Size-weighted mean; items without a known size count equally. */
    private static double weighted(List<ItemProgress> items, java.util.function.ToDoubleFunction<ItemProgress> f) {
        if (items.isEmpty()) return 0.0;
        double wsum = 0, acc = 0;
        boolean sized = items.stream().allMatch(i -> i.bytesTotal() > 0);
        for (ItemProgress i : items) {
            double wt = sized ? i.bytesTotal() : 1.0;
            wsum += wt;
            acc += wt * f.applyAsDouble(i);
        }
        return wsum <= 0 ? 0.0 : acc / wsum;
    }

    /** Never go backward (§5.1 "monotonic"): a restarted phase changes the label, not the bar. */
    public static int monotonic(int previous, int computed, boolean enforce) {
        int c = clamp(computed);
        return enforce ? Math.max(clamp(previous), c) : c;
    }

    /** Percent is meaningful to show only in COMPRESSING (video) and UPLOADING (§5.4 rule 1). */
    public static String typeOf(JobState state, boolean video) {
        return switch (state.progress) {
            case NONE -> "NONE";
            case INDETERMINATE -> "INDETERMINATE";
            case DETERMINATE -> "DETERMINATE";
            case DETERMINATE_VIDEO -> video ? "DETERMINATE" : "INDETERMINATE";
            case COMPLETE -> "COMPLETE";
            case FROZEN -> "FROZEN";
        };
    }

    private static int clamp(int v) { return Math.max(0, Math.min(100, v)); }
}
