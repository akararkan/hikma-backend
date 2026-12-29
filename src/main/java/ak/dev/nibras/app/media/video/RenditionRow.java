package ak.dev.nibras.app.media.video;

import java.util.UUID;

/** One produced rendition (an MP4 rung or an HLS rung playlist). */
public record RenditionRow(UUID videoId, int processingVersion, int rung, String codec, String packaging, int width, int height,
                           Double fps, Long videoBitrate, Long audioBitrate, boolean audioCopied, long sizeBytes, String rateMode,
                           Double crf, String preset, String qualityMetric, Double qualityMean, Double qualityP1,
                           boolean noGain, boolean qualityFallback, String storageKey, Long encodeMs,
                           boolean sizeFactorExceeded) {
    /** Pre-size-factor arity (tests, callers that do not know the flag). */
    public RenditionRow(UUID videoId, int processingVersion, int rung, String codec, String packaging, int width, int height,
                        Double fps, Long videoBitrate, Long audioBitrate, boolean audioCopied, long sizeBytes, String rateMode,
                        Double crf, String preset, String qualityMetric, Double qualityMean, Double qualityP1,
                        boolean noGain, boolean qualityFallback, String storageKey, Long encodeMs) {
        this(videoId, processingVersion, rung, codec, packaging, width, height, fps, videoBitrate, audioBitrate, audioCopied, sizeBytes,
                rateMode, crf, preset, qualityMetric, qualityMean, qualityP1, noGain, qualityFallback, storageKey, encodeMs, false);
    }
}
