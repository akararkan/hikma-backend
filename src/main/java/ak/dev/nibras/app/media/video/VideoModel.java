package ak.dev.nibras.app.media.video;

import java.util.EnumSet;
import java.util.List;
import java.util.Set;

/** Shared vocabulary of the video pipeline: state machine, lanes, strategies and the planner's output records. */
public final class VideoModel {

    private VideoModel() { }

    /**
     * Processing status (spec §10.2). Separate from moderation status: a rendition may exist and still must not be
     * public until the owning post is visible ({@link VideoExposureGate}).
     * <pre>
     * PENDING_UPLOAD → UPLOADED → VALIDATING → PLANNING → PROCESSING → READY
     *                     │            │           │          ├→ PARTIAL → READY | FAILED
     *                     ↓            ↓           ↓          ↓
     *                 REJECTED     REJECTED/FAILED         FAILED
     * </pre>
     */
    public enum Status {
        PENDING_UPLOAD, UPLOADED, VALIDATING, PLANNING, PROCESSING, PARTIAL, READY, REJECTED, FAILED;

        public Set<Status> next() {
            return switch (this) {
                case PENDING_UPLOAD -> EnumSet.of(UPLOADED, REJECTED);
                case UPLOADED -> EnumSet.of(VALIDATING, PLANNING, PROCESSING, REJECTED, FAILED);
                case VALIDATING -> EnumSet.of(PLANNING, REJECTED, FAILED, PROCESSING);
                case PLANNING -> EnumSet.of(PROCESSING, REJECTED, FAILED, PARTIAL, READY);
                case PROCESSING -> EnumSet.of(PARTIAL, READY, FAILED, REJECTED, PROCESSING);
                case PARTIAL -> EnumSet.of(READY, FAILED, PROCESSING, PARTIAL);
                case READY -> EnumSet.of(PROCESSING, UPLOADED);          // a new processingVersion starts over
                case FAILED -> EnumSet.of(UPLOADED, PROCESSING);        // operator requeue
                case REJECTED -> EnumSet.noneOf(Status.class);          // permanent
            };
        }

        public boolean canMoveTo(Status to) { return this == to || next().contains(to); }
        public boolean terminal() { return this == READY || this == REJECTED || this == FAILED; }
        /** At least one rendition may already play. */
        public boolean playableState() { return this == PARTIAL || this == READY; }
    }

    /** Fast = first playable rung + poster; Enhance = top rung at slow preset, ladder, packaging; Promotion = AV1 for popular videos. */
    public enum Lane { FAST, ENHANCE, PROMOTION }

    public enum Strategy {
        /** Copy streams, strip metadata, +faststart. Zero quality loss. */
        REMUX,
        /** Compatible but inefficient: find the smallest file that passes the quality gate. */
        QUALITY_REENCODE,
        /** Not web-friendly (HEVC, 10-bit, HDR, VFR, rotation…): high-quality transcode, size may exceed the source. */
        COMPAT_TRANSCODE,
        /** Explicit size ceiling below the global limit (spec §7). */
        TARGET_SIZE
    }

    public enum RateMode { REMUX, CAPPED_CRF, TWO_PASS }

    /** One rendition the planner wants. {@code rung} is the short edge in pixels (also the label). */
    public record RungPlan(int rung, int width, int height, double fps, boolean top, RateMode mode, String codec,
                           int crfStart, int crfMin, int crfMax, long startKbps, long ceilingKbps,
                           String preset, Lane lane, boolean audioCopy, int audioKbps, boolean mono) { }

    /**
     * The planner's answer (spec §4). {@code unreachable} is set only in target-size mode, with the smallest size that
     * still preserves quality so the caller can report TARGET_UNREACHABLE with an honest number (§7).
     */
    public record Plan(Strategy strategy, boolean toneMapHdr, boolean constantFps, boolean singleRendition,
                       boolean applyRotation, boolean fixPixelAspect, List<RungPlan> rungs, long predictedBytes,
                       String reason, boolean unreachable, long smallestQualityBytes) {

        public RungPlan top() { return rungs.stream().filter(RungPlan::top).findFirst().orElse(rungs.get(rungs.size() - 1)); }
    }
}
