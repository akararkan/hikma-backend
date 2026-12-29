package ak.dev.nibras.app.create.probe;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;

class ImageHeaderTest {

    /** A minimal JPEG: SOI, an EXIF APP1 carrying the orientation (or none when 0), and a baseline SOF0. */
    static byte[] jpeg(int width, int height, int orientation) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        o.writeBytes(new byte[]{(byte) 0xFF, (byte) 0xD8});
        if (orientation > 0) {
            byte[] tiff = {'I', 'I', 0x2A, 0, 8, 0, 0, 0,   // little-endian header, IFD0 at 8
                    1, 0,                                     // one entry
                    0x12, 0x01, 3, 0, 1, 0, 0, 0, (byte) orientation, 0, 0, 0,   // tag 0x0112, SHORT, count 1, value
                    0, 0, 0, 0};                              // no next IFD
            int len = 2 + 6 + tiff.length;
            o.writeBytes(new byte[]{(byte) 0xFF, (byte) 0xE1, (byte) (len >> 8), (byte) len});
            o.writeBytes("Exif\0\0".getBytes(StandardCharsets.ISO_8859_1));
            o.writeBytes(tiff);
        }
        o.writeBytes(new byte[]{(byte) 0xFF, (byte) 0xC0, 0, 17, 8, (byte) (height >> 8), (byte) height, (byte) (width >> 8), (byte) width,
                3, 1, 0x22, 0, 2, 0x11, 1, 3, 0x11, 1});
        o.writeBytes(new byte[]{(byte) 0xFF, (byte) 0xD9});
        return o.toByteArray();
    }

    static byte[] png(int w, int h, boolean apng) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        o.writeBytes(new byte[]{(byte) 0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A});
        o.writeBytes(new byte[]{0, 0, 0, 13, 'I', 'H', 'D', 'R'});
        o.writeBytes(new byte[]{(byte) (w >> 24), (byte) (w >> 16), (byte) (w >> 8), (byte) w, (byte) (h >> 24), (byte) (h >> 16), (byte) (h >> 8), (byte) h});
        o.writeBytes(new byte[]{8, 6, 0, 0, 0, 0, 0, 0, 0});
        if (apng) o.writeBytes(new byte[]{0, 0, 0, 8, 'a', 'c', 'T', 'L', 0, 0, 0, 2, 0, 0, 0, 0, 0, 0, 0, 0});
        o.writeBytes(new byte[]{0, 0, 0, 0, 'I', 'D', 'A', 'T', 0, 0, 0, 0});
        return o.toByteArray();
    }

    @Test
    void jpegSizeIsReadFromTheStartOfFrameMarker() {
        ImageHeader.Info i = ImageHeader.read(jpeg(4000, 3000, 0));
        assertThat(i).isNotNull();
        assertThat(i.format()).isEqualTo("jpeg");
        assertThat(i.width()).isEqualTo(4000);
        assertThat(i.height()).isEqualTo(3000);
        assertThat(i.orientation()).isEqualTo(1);
        assertThat(i.orientedWidth()).isEqualTo(4000);
    }

    @Test
    void exifOrientationSixSwapsTheAxes() {
        ImageHeader.Info i = ImageHeader.read(jpeg(4000, 3000, 6));
        assertThat(i.orientation()).isEqualTo(6);
        assertThat(i.swapsAxes()).isTrue();
        assertThat(i.orientedWidth()).isEqualTo(3000);
        assertThat(i.orientedHeight()).isEqualTo(4000);
    }

    @Test
    void allEightOrientationsAreUnderstood() {
        for (int o = 1; o <= 8; o++) {
            ImageHeader.Info i = ImageHeader.read(jpeg(600, 400, o));
            assertThat(i.orientation()).as("orientation " + o).isEqualTo(o);
            assertThat(i.swapsAxes()).isEqualTo(o >= 5);
        }
    }

    @Test
    void anOutOfRangeOrientationIsTreatedAsUpright() {
        assertThat(ImageHeader.read(jpeg(600, 400, 9)).orientation()).isEqualTo(1);
    }

    @Test
    void pngSizeAndApng() {
        ImageHeader.Info i = ImageHeader.read(png(1080, 1920, false));
        assertThat(i.format()).isEqualTo("png");
        assertThat(i.width()).isEqualTo(1080);
        assertThat(i.height()).isEqualTo(1920);
        assertThat(i.animated()).isFalse();
        assertThat(ImageHeader.read(png(10, 10, true)).animated()).isTrue();
    }

    @Test
    void gifSizeAndAnimation() {
        byte[] g = new byte[64];
        System.arraycopy("GIF89a".getBytes(StandardCharsets.US_ASCII), 0, g, 0, 6);
        g[6] = (byte) 200; g[7] = 0; g[8] = (byte) 100; g[9] = 0;
        assertThat(ImageHeader.read(g).width()).isEqualTo(200);
        assertThat(ImageHeader.read(g).animated()).isFalse();
        System.arraycopy("NETSCAPE2.0".getBytes(StandardCharsets.US_ASCII), 0, g, 20, 11);
        assertThat(ImageHeader.read(g).animated()).isTrue();
    }

    @Test
    void webpExtendedHeaderCarriesTheCanvasAndTheAnimationFlag() {
        byte[] w = new byte[40];
        System.arraycopy("RIFF".getBytes(StandardCharsets.US_ASCII), 0, w, 0, 4);
        System.arraycopy("WEBP".getBytes(StandardCharsets.US_ASCII), 0, w, 8, 4);
        System.arraycopy("VP8X".getBytes(StandardCharsets.US_ASCII), 0, w, 12, 4);
        w[20] = 0x02;                                   // animation flag
        int cw = 1199, ch = 799;                        // stored minus one
        w[24] = (byte) cw; w[25] = (byte) (cw >> 8); w[26] = (byte) (cw >> 16);
        w[27] = (byte) ch; w[28] = (byte) (ch >> 8); w[29] = (byte) (ch >> 16);
        ImageHeader.Info i = ImageHeader.read(w);
        assertThat(i.format()).isEqualTo("webp");
        assertThat(i.width()).isEqualTo(1200);
        assertThat(i.height()).isEqualTo(800);
        assertThat(i.animated()).isTrue();
    }

    @Test
    void garbageTruncatedAndTooShortInputNeverThrow() {
        assertThat(ImageHeader.read(null)).isNull();
        assertThat(ImageHeader.read(new byte[0])).isNull();
        assertThat(ImageHeader.read(new byte[]{1, 2, 3})).isNull();
        byte[] truncated = new byte[8];
        System.arraycopy(jpeg(100, 100, 3), 0, truncated, 0, 8);          // cut before the SOF marker
        assertThat(ImageHeader.read(truncated)).isNull();
        byte[] junk = new byte[300];
        new java.util.Random(7).nextBytes(junk);
        junk[0] = (byte) 0xFF; junk[1] = (byte) 0xD8;                      // looks like a JPEG, is noise
        ImageHeader.read(junk);                                            // must simply not throw
    }

    @Test
    void aDimensionOfZeroIsNotASize() {
        assertThat(ImageHeader.read(jpeg(0, 100, 0))).isNull();
    }
}
