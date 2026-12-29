package ak.dev.nibras.app.media.video;

import ak.dev.nibras.app.media.video.VideoModel.*;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * The quality-first compression planner (spec §4). A pure function of the probe, the use case and the configuration:
 * no I/O, no ffmpeg, fully unit-testable. It decides <i>what to attempt</i>; the quality gate in the worker decides
 * whether the attempt may ship.
 *
 * <p>Savings come from encoding efficiency, never from shrinking resolution or frame rate: the top rung keeps the source
 * size (up to the cap) and the source rate (up to 60 fps), no rung is ever above the source, and no rung asks for more
 * bits than the source has.</p>
 */
public final class VideoPlanner {

    private VideoPlanner() { }

    /** Standard ladder steps, descending (short edge in px). */
    public static final int[] STEPS = {1080, 720, 480, 360, 240};

    /** {startKbps, ceilingKbps, audioKbps} per standard step (spec §6 table). */
    private static long[] ladder(int step) {
        return switch (step) {
            case 240 -> new long[]{400, 700, 64};
            case 360 -> new long[]{800, 1300, 96};
            case 480 -> new long[]{1300, 2200, 96};
            case 720 -> new long[]{2500, 4500, 128};
            default -> new long[]{4500, 8000, 128};
        };
    }

    private static final Set<String> H264_PROFILES = Set.of("high", "main", "baseline", "constrained baseline");

    public static Plan plan(ProbeInfo p, String useCase, Long targetBytes, long sourceBytes, VideoProperties cfg) {
        // ── geometry: oriented, square-pixel, even, capped, never upscaled ────────────────────────────────
        double sar = p.squarePixels() ? 1.0 : (double) p.sarNum() / p.sarDen();
        boolean quarterTurn = p.rotation() == 90 || p.rotation() == 270;
        double codedW = p.width() * sar, codedH = p.height();
        double ow = quarterTurn ? codedH : codedW;
        double oh = quarterTurn ? codedW : codedH;
        int shortSrc = (int) Math.round(Math.min(ow, oh));
        int cap = cfg.getTopRungCap();
        double scale = shortSrc > cap ? (double) cap / shortSrc : 1.0;
        int topW = even(ow * scale), topH = even(oh * scale);
        int topShort = Math.min(topW, topH);

        double srcFps = p.fps() > 0 ? p.fps() : 30.0;
        double topFps = Math.min(srcFps, 60.0);

        // ── is the source web-friendly as it is? ──────────────────────────────────────────────────────────
        boolean sdr = !p.hdr();
        boolean h264 = p.vcodec().equalsIgnoreCase("h264")
                && H264_PROFILES.contains(p.vprofile().toLowerCase(Locale.ROOT))
                && p.pixFmt().equalsIgnoreCase("yuv420p") && p.bitDepth() == 8;
        boolean geometryOk = scale == 1.0 && p.rotation() == 0 && p.squarePixels()
                && p.width() % 2 == 0 && p.height() % 2 == 0;
        boolean ratesOk = !p.vfr() && srcFps <= 60.5;
        boolean compatible = h264 && sdr && geometryOk && ratesOk;

        double efficientBpp = cfg.getSizePolicy().getBppTarget() * cfg.getSizePolicy().getEfficientBppFactor();
        boolean tiny = sourceBytes <= cfg.getSizePolicy().getRemuxBelowBytes();

        // ── audio ─────────────────────────────────────────────────────────────────────────────────────────
        boolean mono = p.aChannels() == 1;
        boolean aacCopyable = p.hasAudio() && p.acodec().equalsIgnoreCase("aac") && p.aChannels() <= 2
                && (p.aBitrate() <= 0 || p.aBitrate() >= cfg.getAudio().getCopyIfAacAtLeastKbps() * 1000L)
                && (p.aprofile().isBlank() || p.aprofile().equalsIgnoreCase("LC"));
        int topAudioKbps = !p.hasAudio() ? 0 : mono ? cfg.getAudio().getMonoBitrateKbps() : cfg.getAudio().getAacBitrateKbps();
        if (p.hasAudio() && p.aBitrate() > 0) topAudioKbps = (int) Math.min(topAudioKbps, Math.max(32, p.aBitrate() / 1000));

        boolean single = cfg.singleRenditionFor(useCase) || p.durationS() <= cfg.getSizePolicy().getShortClipSeconds()
                || topShort < cfg.getSizePolicy().getLadderMinShortEdge();

        // ── target-size mode (spec §7) ────────────────────────────────────────────────────────────────────
        if (targetBytes != null && targetBytes > 0 && p.durationS() > 0) {
            return targetSize(p, useCase, targetBytes, topW, topH, topFps, mono, topAudioKbps, cfg, h264, sdr);
        }

        Strategy strategy;
        String reason;
        if (!compatible) {
            strategy = Strategy.COMPAT_TRANSCODE;
            reason = "not web-friendly as is (" + incompatibility(p, h264, sdr, geometryOk, ratesOk) + ")";
        } else if (tiny) {
            strategy = Strategy.REMUX;
            reason = "source is below the remux threshold (" + sourceBytes + " bytes)";
        } else if (p.bpp() <= efficientBpp) {
            strategy = Strategy.REMUX;
            reason = String.format(Locale.ROOT, "already efficient (%.3f bpp ≤ %.3f)", p.bpp(), efficientBpp);
        } else {
            strategy = Strategy.QUALITY_REENCODE;
            reason = String.format(Locale.ROOT, "inefficient source (%.3f bpp > %.3f): quality-gated re-encode", p.bpp(), efficientBpp);
        }

        // ── rungs ─────────────────────────────────────────────────────────────────────────────────────────
        List<RungPlan> rungs = new ArrayList<>();
        int fastRungId = single ? topShort : (topShort <= 480 ? topShort : 480);
        boolean topRemux = strategy == Strategy.REMUX;
        String slowOrFast = p.durationS() <= 60 ? cfg.getQuality().getH264().getPreset() : cfg.getQuality().getH264().getFastLanePreset();

        boolean topIsFast = single || topRemux || topShort == fastRungId;
        String topPreset = single ? slowOrFast : topIsFast ? cfg.getQuality().getH264().getFastLanePreset() : cfg.getQuality().getH264().getPreset();
        rungs.add(rung(p, topShort, topW, topH, topFps, true, topRemux, strategy, topIsFast ? Lane.FAST : Lane.ENHANCE, topPreset,
                aacCopyable && p.hasAudio(), topAudioKbps, mono, cfg));

        if (!single) {
            for (int step : STEPS) {
                if (step >= topShort) continue;
                int w = even(topW * (double) step / topShort), h = even(topH * (double) step / topShort);
                double fps = srcFps > 33 ? Math.min(30.0, topFps) : topFps;       // lower rungs may use 30 fps for 50/60 fps sources
                boolean isFast = step == fastRungId && !topRemux;
                rungs.add(rung(p, step, w, h, fps, false, false, strategy == Strategy.COMPAT_TRANSCODE ? Strategy.COMPAT_TRANSCODE : Strategy.QUALITY_REENCODE,
                        isFast ? Lane.FAST : Lane.ENHANCE, cfg.getQuality().getH264().getFastLanePreset(), false,
                        mono ? Math.min(96, (int) ladder(step)[2]) : (int) ladder(step)[2], mono, cfg));
            }
        }
        // the fast rung when the top is above 480 and no 480 step was generated (e.g. a 600 px source's 480 step does exist; guard anyway)
        if (rungs.stream().noneMatch(r -> r.lane() == Lane.FAST)) rungs.set(0, withLane(rungs.get(0), Lane.FAST));

        rungs.sort((x, y) -> Integer.compare(y.rung(), x.rung()));
        long predicted = 0;
        for (RungPlan r : rungs) predicted += predictedBytes(p, r, sourceBytes);
        return new Plan(strategy, p.hdr(), p.vfr() || srcFps > 60.5, single, p.rotation() != 0, !p.squarePixels(), List.copyOf(rungs),
                predicted, reason, false, 0);
    }

    /**
     * "Add lower rungs only if they add value" (spec §4.2): when the top rendition is a remux of an already-efficient source,
     * a lower rung that is not clearly smaller than it gives an adaptive player nothing to switch down to. Pure so the
     * processor and the benchmark apply the very same rule.
     */
    public static boolean ladderRungAddsValue(long remuxedTopBytes, long rungBytes, double noGainThreshold) {
        return remuxedTopBytes <= 0 || rungBytes < remuxedTopBytes * (1.0 - noGainThreshold);
    }

    // ── one rung ──────────────────────────────────────────────────────────────────────────────────────────

    /**
     * Bitrate budget (spec §4.3): start = bpp_target × w × h × fps, ceiling leaves headroom for hard scenes; both are
     * clipped to the ladder's ceiling for the step and — never higher than the source — to the source's own bitrate.
     */
    private static RungPlan rung(ProbeInfo p, int rungId, int w, int h, double fps, boolean top, boolean remux, Strategy strategy,
                                 Lane lane, String preset, boolean audioCopy, int audioKbps, boolean mono, VideoProperties cfg) {
        VideoProperties.H264 x = cfg.getQuality().getH264();
        double bppTarget = cfg.getSizePolicy().getBppTarget();
        long start = Math.max(150, Math.round(bppTarget * w * h * fps / 1000.0));
        long ceiling = Math.round(start * 1.8);
        int nearest = nearestStep(rungId);
        long[] l = ladder(nearest);
        double areaRatio = (double) w * h / (stepArea(nearest, w, h, rungId));
        ceiling = Math.min(ceiling, Math.round(l[1] * Math.max(1.0, areaRatio)));
        long srcKbps = p.effectiveVideoBitrate() / 1000;
        boolean compat = strategy == Strategy.COMPAT_TRANSCODE;
        if (srcKbps > 0 && !compat) {                      // never a rung bitrate higher than the source's
            ceiling = Math.min(ceiling, Math.max(150, (long) (srcKbps * cfg.getQuality().getMaxBitrateVsSource())));
            start = Math.min(start, ceiling);
        } else if (srcKbps > 0) {                           // a transcode may need more than the source had, within the size factor
            long cap = Math.round(srcKbps * cfg.getSizePolicy().getCompatibilityTranscodeMaxSizeFactor());
            ceiling = Math.max(Math.min(ceiling, cap), start);
        }
        return new RungPlan(rungId, w, h, fps, top, remux ? RateMode.REMUX : RateMode.CAPPED_CRF, "h264",
                x.getCrf(), x.getMinCrf(), compat ? Math.max(x.getMaxCrf(), x.getCompatMaxCrf()) : x.getMaxCrf(), start, ceiling, preset, lane, audioCopy, audioKbps, mono);
    }

    private static int nearestStep(int rungId) {
        for (int s : STEPS) if (rungId >= s) return s;
        return 240;
    }

    /** Pixel area of the standard step at the same aspect as w×h (so non-standard top rungs scale the ladder ceiling). */
    private static double stepArea(int step, int w, int h, int rungId) {
        double ratio = (double) step / Math.max(1, rungId);
        return w * ratio * h * ratio;
    }

    private static RungPlan withLane(RungPlan r, Lane lane) {
        return new RungPlan(r.rung(), r.width(), r.height(), r.fps(), r.top(), r.mode(), r.codec(), r.crfStart(), r.crfMin(), r.crfMax(),
                r.startKbps(), r.ceilingKbps(), r.preset(), lane, r.audioCopy(), r.audioKbps(), r.mono());
    }

    private static long predictedBytes(ProbeInfo p, RungPlan r, long sourceBytes) {
        if (r.mode() == RateMode.REMUX) return sourceBytes;
        double dur = Math.max(0.0, p.durationS());
        return (long) ((r.startKbps() * 1000.0 / 8.0 + r.audioKbps() * 1000.0 / 8.0) * dur);
    }

    // ── target-size mode (spec §7) ────────────────────────────────────────────────────────────────────────

    private static Plan targetSize(ProbeInfo p, String useCase, long targetBytes, int topW, int topH, double topFps, boolean mono,
                                   int audioKbps, VideoProperties cfg, boolean h264, boolean sdr) {
        double dur = p.durationS();
        double bppFloor = cfg.getSizePolicy().getBppFloor();
        int topShort = Math.min(topW, topH);
        List<int[]> candidates = new ArrayList<>();            // {rung, w, h}
        candidates.add(new int[]{topShort, topW, topH});
        for (int step : STEPS) {
            if (step >= topShort) continue;
            candidates.add(new int[]{step, even(topW * (double) step / topShort), even(topH * (double) step / topShort)});
        }
        long smallest = Long.MAX_VALUE;
        for (int[] c : candidates) {
            double fps = c[0] == topShort ? topFps : Math.min(30.0, topFps);
            double videoBps = (targetBytes * 8.0 * 0.95 - audioKbps * 1000.0 * dur) / dur;
            double bpp = videoBps / ((double) c[1] * c[2] * fps);
            smallest = Math.min(smallest, (long) ((bppFloor * c[1] * c[2] * fps + audioKbps * 1000.0) * dur / 8.0));
            if (videoBps > 0 && bpp >= bppFloor) {
                long kbps = (long) (videoBps / 1000.0);
                RungPlan r = new RungPlan(c[0], c[1], c[2], fps, c[0] == topShort, RateMode.TWO_PASS, "h264",
                        cfg.getQuality().getH264().getCrf(), cfg.getQuality().getH264().getMinCrf(), cfg.getQuality().getH264().getMaxCrf(),
                        kbps, Math.round(kbps * 1.25), cfg.getQuality().getH264().getPreset(), Lane.FAST, false, audioKbps, mono);
                String reason = c[0] == topShort ? "target size reachable at the top rung"
                        : "target size reachable only after stepping down to " + c[0] + "p";
                return new Plan(Strategy.TARGET_SIZE, p.hdr(), true, true, p.rotation() != 0, !p.squarePixels(), List.of(r),
                        targetBytes, reason, false, 0);
            }
        }
        return new Plan(Strategy.TARGET_SIZE, p.hdr(), true, true, p.rotation() != 0, !p.squarePixels(),
                List.of(new RungPlan(topShort, topW, topH, topFps, true, RateMode.TWO_PASS, "h264", 20, 16, 23, 0, 0, "slow", Lane.FAST, false, audioKbps, mono)),
                0, "TARGET_UNREACHABLE: below the quality floor even at the smallest rung", true, smallest == Long.MAX_VALUE ? 0 : smallest);
    }

    // ── helpers ───────────────────────────────────────────────────────────────────────────────────────────

    static int even(double v) {
        int r = (int) Math.round(v / 2.0) * 2;
        return Math.max(2, r);
    }

    private static String incompatibility(ProbeInfo p, boolean h264, boolean sdr, boolean geometryOk, boolean ratesOk) {
        List<String> why = new ArrayList<>();
        if (!h264) why.add(p.vcodec() + "/" + p.pixFmt() + (p.bitDepth() > 8 ? "/" + p.bitDepth() + "-bit" : ""));
        if (!sdr) why.add("HDR");
        if (!geometryOk) why.add(p.rotation() != 0 ? "rotation " + p.rotation() : p.squarePixels() ? "size/odd dimensions" : "non-square pixels");
        if (p.vfr()) why.add("variable frame rate");
        if (p.fps() > 60.5) why.add(String.format(Locale.ROOT, "%.0f fps", p.fps()));
        return String.join(", ", why);
    }
}
