package ak.dev.nibras.app.create.probe;

import ak.dev.nibras.app.common.exception.BadRequestException;
import ak.dev.nibras.app.create.CreateProperties;
import ak.dev.nibras.app.media.service.FileSignatureInspector;
import ak.dev.nibras.app.media.video.ProbeInfo;
import ak.dev.nibras.app.media.video.VideoEngine;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Early validation before a big upload (docs/create/CREATE_FLOW.md section 4): what is this file, how big is it on screen once
 * rotated, will it need compression. The type comes from the BYTES, never from the extension or the client's content type.
 * A truncated prefix is enough for photos; a video's size is read only when its header is inside the prefix.
 */
@Slf4j
@Service
public class MediaProbeService {

    public record Result(String kind, String mime, Integer width, Integer height, Integer orientation, Integer orientedWidth,
                         Integer orientedHeight, Double aspectRatio, Long durationMs, boolean animated, boolean tooSmall,
                         boolean allowed, List<String> warnings, List<String> errors) { }

    /** The optional JSON "pure size check" request: nothing was uploaded, the client only declares. */
    public record Declared(String mime, Long sizeBytes, Integer declaredWidth, Integer declaredHeight, String surface) { }

    private final CreateProperties props;
    private final FileSignatureInspector sniffer;
    private final ObjectProvider<VideoEngine> video;

    public MediaProbeService(CreateProperties props, FileSignatureInspector sniffer, ObjectProvider<VideoEngine> video) {
        this.props = props; this.sniffer = sniffer; this.video = video;
    }

    /** @param head the first bytes of the file (at most {@code nibras.create.probe.max-bytes}); {@code declaredSize} is the whole file's size, if known */
    public Result probe(byte[] head, Long declaredSize, String surface) {
        List<String> warnings = new ArrayList<>(), errors = new ArrayList<>();
        if (head == null || head.length < 12) {
            errors.add("CORRUPT_FILE");
            return new Result("UNKNOWN", null, null, null, null, null, null, null, null, false, false, false, warnings, errors);
        }
        FileSignatureInspector.Sniff sniff = sniffer.inspect(head);
        if (sniff.executable()) {
            errors.add("UNSUPPORTED_FORMAT");
            return new Result("UNKNOWN", sniff.detected(), null, null, null, null, null, null, null, false, false, false, warnings, errors);
        }
        return switch (sniff.family()) {
            case IMAGE -> image(head, sniff, warnings, errors);
            case VIDEO -> video(head, sniff, declaredSize, surface, warnings, errors);
            default -> {
                errors.add("UNSUPPORTED_FORMAT");
                yield new Result("UNKNOWN", sniff.detected(), null, null, null, null, null, null, null, false, false, false, warnings, errors);
            }
        };
    }

    /** A pure declaration (no bytes): only size and the declared dimensions can be judged. */
    public Result probeDeclared(Declared d) {
        List<String> warnings = new ArrayList<>(), errors = new ArrayList<>();
        String mime = d == null || d.mime() == null ? "" : d.mime().toLowerCase(Locale.ROOT);
        boolean video = mime.startsWith("video/");
        boolean image = mime.startsWith("image/");
        if (!video && !image) { errors.add("UNSUPPORTED_FORMAT"); return new Result("UNKNOWN", mime, null, null, null, null, null, null, null, false, false, false, warnings, errors); }
        if (image && (mime.contains("heic") || mime.contains("heif"))) errors.add("UNSUPPORTED_FORMAT");
        long size = d.sizeBytes() == null ? 0 : d.sizeBytes();
        sizeJudgement(video, size, warnings, errors);
        Integer w = d.declaredWidth(), h = d.declaredHeight();
        boolean sized = w != null && h != null && w > 0 && h > 0;
        boolean small = image && sized && Math.max(w, h) < props.getProbe().getLowResolutionEdge();
        if (small) warnings.add("LOW_RESOLUTION");
        return new Result(video ? "VIDEO" : "IMAGE", mime, sized ? w : null, sized ? h : null, null, sized ? w : null, sized ? h : null,
                sized ? round4((double) w / h) : null, null, false, small, errors.isEmpty(), warnings, errors);
    }

    private Result image(byte[] head, FileSignatureInspector.Sniff sniff, List<String> warnings, List<String> errors) {
        String format = sniff.detected() == null ? "" : sniff.detected().toLowerCase(Locale.ROOT);
        String mime = "image/" + (format.isEmpty() ? "unknown" : format);
        if (format.contains("heic") || format.contains("heif") || format.contains("avif")) {
            // the server refuses HEIC (IMAGE_HEIC_UNSUPPORTED): the client converts to JPEG first
            errors.add("UNSUPPORTED_FORMAT");
            return new Result("IMAGE", mime, null, null, null, null, null, null, null, false, false, false, warnings, errors);
        }
        ImageHeader.Info info = ImageHeader.read(head);
        if (info == null) {
            errors.add("CORRUPT_FILE");
            return new Result("IMAGE", mime, null, null, null, null, null, null, null, false, false, false, warnings, errors);
        }
        boolean small = Math.max(info.width(), info.height()) < props.getProbe().getLowResolutionEdge();
        if (small) warnings.add("LOW_RESOLUTION");
        int ow = info.orientedWidth(), oh = info.orientedHeight();
        return new Result("IMAGE", "image/" + info.format(), info.width(), info.height(), info.orientation(), ow, oh,
                round4((double) ow / oh), null, info.animated(), small, true, warnings, errors);
    }

    private Result video(byte[] head, FileSignatureInspector.Sniff sniff, Long declaredSize, String surface, List<String> warnings, List<String> errors) {
        String mime = "video/" + (sniff.detected() == null ? "mp4" : sniff.detected());
        if (declaredSize != null) sizeJudgement(true, declaredSize, warnings, errors);
        Integer w = null, h = null, ow = null, oh = null;
        Long durationMs = null;
        VideoEngine engine = video.getIfAvailable();
        if (engine != null && props.getProbe().isFfprobeEnabled()) {
            Path tmp = null;
            try {
                tmp = Files.createTempFile("probe-", ".bin");
                Files.write(tmp, head);
                ProbeInfo p = engine.probe(tmp);
                if (p.hasVideo() && p.width() > 0 && p.height() > 0) {
                    w = p.width(); h = p.height(); ow = p.orientedWidth(); oh = p.orientedHeight();
                    if (p.durationS() > 0) durationMs = Math.round(p.durationS() * 1000.0);
                }
            } catch (RuntimeException e) {
                // the header (moov) is not inside the prefix, or the file is not a video: only the size check applies
                log.debug("[CREATE] video probe could not read the prefix: {}", e.getMessage());
            } catch (java.io.IOException e) {
                log.debug("[CREATE] video probe temp file failed: {}", e.getMessage());
            } finally {
                if (tmp != null) try { Files.deleteIfExists(tmp); } catch (java.io.IOException ignored) { /* best effort */ }
            }
        }
        if (durationMs != null && surface != null) {
            int limit = switch (surface.toUpperCase(Locale.ROOT)) {
                case "REEL" -> props.getLimits().getReelMaxSeconds();
                case "STORY" -> props.getLimits().getStoryMaxSeconds();
                default -> 0;
            };
            if (limit > 0 && durationMs > limit * 1000L) warnings.add("LONG_VIDEO");
        }
        return new Result("VIDEO", mime, w, h, null, ow, oh, ow != null && oh != null && oh > 0 ? round4((double) ow / oh) : null, durationMs,
                false, false, errors.isEmpty(), warnings, errors);
    }

    /** A video over the 30 MiB cap is a warning (compress first); absurdly large is refused. */
    private void sizeJudgement(boolean video, long size, List<String> warnings, List<String> errors) {
        if (!video || size <= 0) return;
        if (size > props.getProbe().getVideoHardMaxBytes()) errors.add("VIDEO_TOO_LARGE");
        else if (size > props.getLimits().getVideoMaxBytes()) warnings.add("NEEDS_COMPRESSION");
    }

    public void requireHeadSize(int length) {
        if (length > props.getProbe().getMaxBytes()) throw new BadRequestException("Send only the first " + props.getProbe().getMaxBytes() + " bytes.", "INVALID_ITEMS");
    }

    private static double round4(double v) { return Math.round(v * 10_000.0) / 10_000.0; }
}
