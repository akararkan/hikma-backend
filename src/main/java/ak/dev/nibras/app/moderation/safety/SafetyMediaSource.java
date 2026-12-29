package ak.dev.nibras.app.moderation.safety;

import ak.dev.nibras.app.media.entity.MediaRendition;
import ak.dev.nibras.app.media.repository.MediaRenditionRepository;
import ak.dev.nibras.app.research.service.S3StorageService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;

/**
 * Reads the stored bytes of an asset for scanning. The classifier only ever receives bytes taken from OUR storage —
 * never a user-supplied URL (spec rule 3). Images use the best web-decodable rendition (never AVIF, which the
 * wrapper's decoder may not read); videos use the smallest playable MP4 that is still ≥ 360 px high, falling back
 * to the stored original while the ladder is still processing.
 */
@Slf4j
@Component
public class SafetyMediaSource {

    private static final List<String> IMAGE_PREFERENCE = List.of("jpeg_1080", "jpeg_1280", "jpeg_1440", "webp_1080", "jpeg", "webp", "original", "jpeg_720", "thumb_320");

    private final MediaRenditionRepository renditions;
    private final S3StorageService storage;
    private final ShieldGemmaProperties props;

    public SafetyMediaSource(MediaRenditionRepository renditions, S3StorageService storage, ShieldGemmaProperties props) {
        this.renditions = renditions;
        this.storage = storage;
        this.props = props;
    }

    /** Decodable image bytes, scaled so the longest edge ≤ prescale-max-dim. */
    public byte[] loadImage(UUID assetId) {
        List<MediaRendition> all = renditions.findByIdMediaId(assetId);
        Optional<MediaRendition> pick = chooseImage(all);
        if (pick.isEmpty()) throw new SourceNotReadyException("no decodable image rendition for " + assetId);
        return prescale(readAll(pick.get().getObjectKey()), props.getPrescaleMaxDim());
    }

    /** The poster rendition of a video, if the pipeline made one. */
    public Optional<byte[]> loadPoster(UUID assetId) {
        return renditions.findByIdMediaId(assetId).stream().filter(r -> "poster".equals(r.getId().getLabel()))
                .findFirst().map(r -> prescale(readAll(r.getObjectKey()), props.getPrescaleMaxDim()));
    }

    /** Downloads the video to {@code dir} and returns the path. */
    public Path downloadVideo(UUID assetId, Path dir) throws IOException {
        List<MediaRendition> all = renditions.findByIdMediaId(assetId);
        Optional<MediaRendition> pick = chooseVideo(all, props.getVideo().getMaxVideoBytes());
        if (pick.isEmpty()) throw new SourceNotReadyException("no playable video rendition for " + assetId + " yet");
        Path out = dir.resolve("video.bin");
        S3StorageService.S3ObjectStream s = storage.getObject(pick.get().getObjectKey());
        try (InputStream in = s.inputStream()) {
            long cap = props.getVideo().getMaxVideoBytes();
            try (var os = Files.newOutputStream(out)) {
                byte[] buf = new byte[64 * 1024];
                long total = 0;
                int n;
                while ((n = in.read(buf)) >= 0) {
                    total += n;
                    if (total > cap) throw new SourceNotReadyException("video larger than the scan cap");
                    os.write(buf, 0, n);
                }
            }
        } catch (RuntimeException | IOException e) {
            Files.deleteIfExists(out);
            throw e;
        }
        return out;
    }

    // ── choice logic (pure, unit-tested) ─────────────────────────────────

    static Optional<MediaRendition> chooseImage(List<MediaRendition> all) {
        for (String label : IMAGE_PREFERENCE) {
            Optional<MediaRendition> m = all.stream().filter(r -> label.equals(r.getId().getLabel()) && decodable(r)).findFirst();
            if (m.isPresent()) return m;
        }
        // optimized-image pipeline labels (img_{variant}_{format}) or anything else with a decodable image mime
        return all.stream().filter(r -> decodable(r) && r.getMime() != null && r.getMime().startsWith("image/"))
                .max(Comparator.comparingInt(r -> r.getWidth() == null ? 0 : Math.min(r.getWidth(), 1440)));
    }

    static Optional<MediaRendition> chooseVideo(List<MediaRendition> all, long maxBytes) {
        List<MediaRendition> mp4 = all.stream().filter(r -> r.getObjectKey() != null
                && (r.getMime() != null && r.getMime().startsWith("video/") || r.getObjectKey().toLowerCase(Locale.ROOT).endsWith(".mp4"))
                && !r.getObjectKey().endsWith(".m4s") && (r.getBytes() == null || r.getBytes() <= maxBytes)).toList();
        Optional<MediaRendition> best = mp4.stream().filter(r -> r.getHeight() != null && r.getHeight() >= 360)
                .min(Comparator.comparingInt(MediaRendition::getHeight));
        return best.isPresent() ? best : mp4.stream().max(Comparator.comparingInt(r -> r.getHeight() == null ? 0 : r.getHeight()));
    }

    private static boolean decodable(MediaRendition r) {
        if (r.getObjectKey() == null) return false;
        String k = r.getObjectKey().toLowerCase(Locale.ROOT);
        return !k.endsWith(".avif") && !k.endsWith(".heic") && !k.endsWith(".svg") && (k.endsWith(".jpg") || k.endsWith(".jpeg") || k.endsWith(".png") || k.endsWith(".webp") || k.contains("original"));
    }

    private byte[] readAll(String key) {
        S3StorageService.S3ObjectStream s = storage.getObject(key);
        try (InputStream in = s.inputStream()) {
            byte[] b = in.readNBytes((int) Math.min(Integer.MAX_VALUE - 8, props.getMaxSourceBytes() + 1));
            if (b.length > props.getMaxSourceBytes()) throw new SourceNotReadyException("image larger than the scan cap");
            return b;
        } catch (IOException e) {
            throw new SourceNotReadyException("cannot read " + key + ": " + e.getMessage());
        }
    }

    /** Same idea as the existing gate's prescale: the model resizes anyway; fall back to the original on any hiccup. */
    static byte[] prescale(byte[] bytes, int maxDim) {
        if (maxDim <= 0 || bytes == null) return bytes;
        try {
            BufferedImage src = ImageIO.read(new ByteArrayInputStream(bytes));
            if (src == null) return bytes;
            int longest = Math.max(src.getWidth(), src.getHeight());
            if (longest <= maxDim) return bytes;
            double f = maxDim / (double) longest;
            int w = Math.max(1, (int) Math.round(src.getWidth() * f)), h = Math.max(1, (int) Math.round(src.getHeight() * f));
            BufferedImage scaled = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
            Graphics2D g = scaled.createGraphics();
            try {
                g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
                g.setColor(Color.WHITE);
                g.fillRect(0, 0, w, h);
                g.drawImage(src, 0, 0, w, h, null);
            } finally { g.dispose(); }
            ByteArrayOutputStream out = new ByteArrayOutputStream(128 * 1024);
            ImageIO.write(scaled, "jpg", out);
            return out.size() > 0 ? out.toByteArray() : bytes;
        } catch (Exception e) {
            return bytes;
        }
    }
}
