package ak.dev.nibras.app.moderation.safety;

import ak.dev.nibras.app.media.entity.MediaRendition;
import org.junit.jupiter.api.Test;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/** Which stored file is scanned (pure choice logic) and the prescale — no storage, no network. */
class SafetyMediaSourceTest {

    private static final UUID ID = UUID.randomUUID();

    private static MediaRendition r(String label, String key, String mime, Integer w, Integer h, Long bytes) {
        return MediaRendition.builder().id(new MediaRendition.MediaRenditionId(ID, label)).objectKey(key).mime(mime)
                .width(w).height(h).bytes(bytes).build();
    }

    @Test
    void prefersTheFeedJpegAndNeverPicksAvif() {
        List<MediaRendition> all = List.of(
                r("avif", "media/x/a.avif", "image/avif", 2000, 1500, 1L),
                r("webp", "media/x/a.webp", "image/webp", 2000, 1500, 1L),
                r("jpeg_1080", "media/x/a_1080.jpg", "image/jpeg", 1080, 810, 1L),
                r("thumb_320", "media/x/t.jpg", "image/jpeg", 320, 240, 1L));
        assertEquals("jpeg_1080", SafetyMediaSource.chooseImage(all).orElseThrow().getId().getLabel());
        assertTrue(SafetyMediaSource.chooseImage(List.of(r("avif", "media/x/a.avif", "image/avif", 100, 100, 1L))).isEmpty());
    }

    @Test
    void fallsBackToTheLargestDecodableImageOfAnyLabel() {
        List<MediaRendition> all = List.of(
                r("img_medium_avif", "images/x/v1/medium.avif", "image/avif", 640, 480, 1L),
                r("img_small_webp", "images/x/v1/small.webp", "image/webp", 320, 240, 1L),
                r("img_large_webp", "images/x/v1/large.webp", "image/webp", 1080, 810, 1L));
        assertEquals("img_large_webp", SafetyMediaSource.chooseImage(all).orElseThrow().getId().getLabel());
    }

    @Test
    void videoPrefersTheSmallestPlayableMp4AtLeast360pHigh() {
        List<MediaRendition> all = List.of(
                r("240p", "media/x/240p.mp4", "video/mp4", 426, 240, 1_000_000L),
                r("480p", "media/x/480p.mp4", "video/mp4", 854, 480, 3_000_000L),
                r("1080p", "media/x/1080p.mp4", "video/mp4", 1920, 1080, 9_000_000L),
                r("hls", "media/x/hls/master.m3u8", "application/vnd.apple.mpegurl", null, null, 10L),
                r("seg", "media/x/hls/480p/seg_000.m4s", "video/iso.segment", null, null, 10L));
        assertEquals("480p", SafetyMediaSource.chooseVideo(all, 100_000_000L).orElseThrow().getId().getLabel());
    }

    @Test
    void videoFallsBackToTheLargestAvailableAndHonoursTheSizeCap() {
        List<MediaRendition> small = List.of(r("240p", "media/x/240p.mp4", "video/mp4", 426, 240, 1_000_000L));
        assertEquals("240p", SafetyMediaSource.chooseVideo(small, 100_000_000L).orElseThrow().getId().getLabel());
        assertTrue(SafetyMediaSource.chooseVideo(small, 10L).isEmpty(), "a rendition above the scan cap is never downloaded");
        assertTrue(SafetyMediaSource.chooseVideo(List.of(), 1L).isEmpty());
    }

    @Test
    void prescaleShrinksLargeImagesAndLeavesSmallOnesAlone() throws Exception {
        BufferedImage big = new BufferedImage(2000, 1000, BufferedImage.TYPE_INT_RGB);   // synthetic flat image
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        ImageIO.write(big, "png", o);
        byte[] scaled = SafetyMediaSource.prescale(o.toByteArray(), 896);
        BufferedImage out = ImageIO.read(new ByteArrayInputStream(scaled));
        assertEquals(896, out.getWidth());
        assertEquals(448, out.getHeight());
        byte[] small = o.toByteArray();
        assertSame(small, SafetyMediaSource.prescale(small, 5000));
        byte[] junk = {1, 2, 3};
        assertSame(junk, SafetyMediaSource.prescale(junk, 896), "undecodable bytes pass through; the service decides");
    }
}
