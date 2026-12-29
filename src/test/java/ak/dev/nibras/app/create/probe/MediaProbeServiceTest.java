package ak.dev.nibras.app.create.probe;

import ak.dev.nibras.app.create.CreateProperties;
import ak.dev.nibras.app.media.service.FileSignatureInspector;
import ak.dev.nibras.app.media.video.VideoEngine;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class MediaProbeServiceTest {

    CreateProperties props = new CreateProperties();
    MediaProbeService probe;

    @SuppressWarnings("unchecked")
    @BeforeEach
    void setUp() {
        ObjectProvider<VideoEngine> none = mock(ObjectProvider.class);
        when(none.getIfAvailable()).thenReturn(null);
        probe = new MediaProbeService(props, new FileSignatureInspector(), none);
    }

    @Test
    void aPhotoIsRecognisedByItsBytesAndMeasuredWithRotationApplied() {
        MediaProbeService.Result r = probe.probe(ImageHeaderTest.jpeg(4000, 3000, 6), 2_000_000L, null);
        assertThat(r.kind()).isEqualTo("IMAGE");
        assertThat(r.allowed()).isTrue();
        assertThat(r.width()).isEqualTo(4000);
        assertThat(r.orientedWidth()).isEqualTo(3000);
        assertThat(r.orientedHeight()).isEqualTo(4000);
        assertThat(r.aspectRatio()).isEqualTo(0.75);
        assertThat(r.orientation()).isEqualTo(6);
        assertThat(r.errors()).isEmpty();
        assertThat(r.warnings()).isEmpty();
    }

    @Test
    void aTinyPhotoWarnsItMayLookBlurryAndIsNotUpscaled() {
        MediaProbeService.Result r = probe.probe(ImageHeaderTest.jpeg(300, 200, 0), 10_000L, null);
        assertThat(r.tooSmall()).isTrue();
        assertThat(r.warnings()).containsExactly("LOW_RESOLUTION");
        assertThat(r.allowed()).isTrue();
        assertThat(r.width()).isEqualTo(300);           // the real size, never a bigger one
    }

    @Test
    void aPngIsReadToo() {
        MediaProbeService.Result r = probe.probe(ImageHeaderTest.png(1080, 1920, false), null, null);
        assertThat(r.mime()).isEqualTo("image/png");
        assertThat(r.aspectRatio()).isEqualTo(0.5625);
    }

    @Test
    void anExecutableRenamedToAPictureIsRefusedByContent() {
        byte[] exe = new byte[64];
        exe[0] = 'M'; exe[1] = 'Z';
        MediaProbeService.Result r = probe.probe(exe, 64L, null);
        assertThat(r.allowed()).isFalse();
        assertThat(r.errors()).containsExactly("UNSUPPORTED_FORMAT");
    }

    @Test
    void emptyOrTinyInputIsCorrupt() {
        assertThat(probe.probe(new byte[0], 0L, null).errors()).containsExactly("CORRUPT_FILE");
        assertThat(probe.probe(new byte[5], 5L, null).errors()).containsExactly("CORRUPT_FILE");
    }

    @Test
    void textIsNotAnImageOrVideo() {
        byte[] text = "just some plain text, not a picture at all".getBytes();
        MediaProbeService.Result r = probe.probe(text, (long) text.length, null);
        assertThat(r.allowed()).isFalse();
    }

    @Test
    void aTruncatedJpegWithoutItsFrameHeaderIsCorrupt() {
        byte[] j = ImageHeaderTest.jpeg(100, 100, 0);
        byte[] cut = java.util.Arrays.copyOf(j, 10);
        MediaProbeService.Result r = probe.probe(cut, 10L, null);
        assertThat(r.allowed()).isFalse();
        assertThat(r.errors()).containsExactly("CORRUPT_FILE");
    }

    @Test
    void declaredVideoOverThirtyMiBNeedsCompressionButIsNotRefused() {
        MediaProbeService.Result r = probe.probeDeclared(new MediaProbeService.Declared("video/mp4", 45_000_000L, 1080, 1920, null));
        assertThat(r.kind()).isEqualTo("VIDEO");
        assertThat(r.allowed()).isTrue();
        assertThat(r.warnings()).containsExactly("NEEDS_COMPRESSION");
        assertThat(r.aspectRatio()).isEqualTo(0.5625);
    }

    @Test
    void theThirtyMiBBoundaryIsExact() {
        long cap = props.getLimits().getVideoMaxBytes();
        assertThat(cap).isEqualTo(31_457_280L);
        assertThat(probe.probeDeclared(new MediaProbeService.Declared("video/mp4", cap, null, null, null)).warnings()).isEmpty();
        assertThat(probe.probeDeclared(new MediaProbeService.Declared("video/mp4", cap + 1, null, null, null)).warnings()).containsExactly("NEEDS_COMPRESSION");
    }

    @Test
    void anAbsurdlyLargeVideoIsRefusedOutright() {
        MediaProbeService.Result r = probe.probeDeclared(new MediaProbeService.Declared("video/mp4", 600_000_000L, null, null, null));
        assertThat(r.allowed()).isFalse();
        assertThat(r.errors()).containsExactly("VIDEO_TOO_LARGE");
    }

    @Test
    void heicIsRefusedBecauseTheServerDoesNotAcceptIt() {
        MediaProbeService.Result r = probe.probeDeclared(new MediaProbeService.Declared("image/heic", 3_000_000L, 4032, 3024, null));
        assertThat(r.allowed()).isFalse();
        assertThat(r.errors()).containsExactly("UNSUPPORTED_FORMAT");
    }

    @Test
    void aDeclaredNonMediaTypeIsUnsupported() {
        assertThat(probe.probeDeclared(new MediaProbeService.Declared("application/pdf", 100L, null, null, null)).errors()).containsExactly("UNSUPPORTED_FORMAT");
        assertThat(probe.probeDeclared(null).errors()).containsExactly("UNSUPPORTED_FORMAT");
    }

    @Test
    void aDeclaredSmallPhotoWarns() {
        MediaProbeService.Result r = probe.probeDeclared(new MediaProbeService.Declared("image/jpeg", 5000L, 200, 200, null));
        assertThat(r.warnings()).containsExactly("LOW_RESOLUTION");
    }
}
