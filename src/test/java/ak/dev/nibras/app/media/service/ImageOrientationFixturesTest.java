package ak.dev.nibras.app.media.service;

import ak.dev.nibras.app.media.config.MediaProperties;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Camera fix (docs/fixes/BRIEF.md §4.3, acceptance 10 and 11), server side: a photo stored with EXIF orientation
 * 1..8 (2, 4, 5 and 7 contain a mirror) comes out upright and NOT mirrored, and the stored file has no EXIF and
 * no GPS left. Fixtures are generated: a 60×30 white "scene" with a red block in its top-start corner, stored the way
 * a camera would for each orientation (the inverse of what the tag asks the viewer to do), plus a GPS tag.
 */
class ImageOrientationFixturesTest {

    private static final int W = 60, H = 30;

    private static BufferedImage scene() {
        BufferedImage p = new BufferedImage(W, H, BufferedImage.TYPE_INT_RGB);
        for (int y = 0; y < H; y++) for (int x = 0; x < W; x++)
            p.setRGB(x, y, (x < 20 && y < 15 ? Color.RED : Color.WHITE).getRGB());
        return p;
    }

    /** What the camera stores for orientation n: the viewer applies tag n to it and must get the scene back. */
    private static BufferedImage stored(BufferedImage p, int n) {
        boolean swap = n >= 5;
        BufferedImage s = new BufferedImage(swap ? H : W, swap ? W : H, BufferedImage.TYPE_INT_RGB);
        for (int y = 0; y < s.getHeight(); y++) for (int x = 0; x < s.getWidth(); x++) {
            int px, py;
            switch (n) {
                case 1 -> { px = x; py = y; }
                case 2 -> { px = W - 1 - x; py = y; }                 // mirrored
                case 3 -> { px = W - 1 - x; py = H - 1 - y; }
                case 4 -> { px = x; py = H - 1 - y; }                 // mirrored (vertical)
                case 5 -> { px = y; py = x; }                         // transpose: mirrored + turned
                case 6 -> { px = W - 1 - y; py = x; }                 // scene turned 90° counter-clockwise
                case 7 -> { px = W - 1 - y; py = H - 1 - x; }         // transverse: mirrored + turned
                default -> { px = y; py = H - 1 - x; }                // 8: scene turned 90° clockwise
            }
            s.setRGB(x, y, p.getRGB(px, py));
        }
        return s;
    }

    /** APP1 "Exif" with IFD0 {Orientation = n, GPS IFD pointer} and a GPS IFD {GPSLatitudeRef = "N"}. */
    private static byte[] exifApp1(int n, ByteOrder order) {
        ByteBuffer t = ByteBuffer.allocate(8 + 2 + 2 * 12 + 4 + 2 + 12 + 4).order(order);
        t.put(order == ByteOrder.BIG_ENDIAN ? new byte[]{'M', 'M'} : new byte[]{'I', 'I'}).putShort((short) 42).putInt(8);
        int gpsAt = 8 + 2 + 2 * 12 + 4;
        t.putShort((short) 2);
        t.putShort((short) 0x0112).putShort((short) 3).putInt(1).putShort((short) n).putShort((short) 0);
        t.putShort((short) 0x8825).putShort((short) 4).putInt(1).putInt(gpsAt);
        t.putInt(0);
        t.putShort((short) 1);
        t.putShort((short) 0x0001).putShort((short) 2).putInt(2).put(new byte[]{'N', 0, 0, 0});
        t.putInt(0);
        byte[] tiff = t.array();
        byte[] head = "Exif\0\0".getBytes(StandardCharsets.ISO_8859_1);
        int len = 2 + head.length + tiff.length;
        ByteBuffer a = ByteBuffer.allocate(2 + len).order(ByteOrder.BIG_ENDIAN);
        a.put((byte) 0xFF).put((byte) 0xE1).putShort((short) len).put(head).put(tiff);
        return a.array();
    }

    private static byte[] jpegWithExif(BufferedImage img, int n, ByteOrder order) throws Exception {
        ByteArrayOutputStream raw = new ByteArrayOutputStream();
        ImageIO.write(img, "jpg", raw);
        byte[] j = raw.toByteArray();
        byte[] app1 = exifApp1(n, order);
        byte[] out = new byte[j.length + app1.length];
        System.arraycopy(j, 0, out, 0, 2);                           // SOI
        System.arraycopy(app1, 0, out, 2, app1.length);              // EXIF first, as cameras write it
        System.arraycopy(j, 2, out, 2 + app1.length, j.length - 2);
        return out;
    }

    private static boolean red(int rgb)   { Color c = new Color(rgb); return c.getRed() > 170 && c.getGreen() < 100 && c.getBlue() < 100; }
    private static boolean white(int rgb) { Color c = new Color(rgb); return c.getRed() > 200 && c.getGreen() > 200 && c.getBlue() > 200; }

    private static boolean contains(byte[] hay, String needle) {
        byte[] n = needle.getBytes(StandardCharsets.ISO_8859_1);
        outer:
        for (int i = 0; i + n.length <= hay.length; i++) {
            for (int k = 0; k < n.length; k++) if (hay[i + k] != n[k]) continue outer;
            return true;
        }
        return false;
    }

    @ParameterizedTest(name = "EXIF orientation {0} → upright, not mirrored, no EXIF/GPS")
    @ValueSource(ints = {1, 2, 3, 4, 5, 6, 7, 8})
    void everyOrientationComesOutUprightAndClean(int n) throws Exception {
        for (ByteOrder order : List.of(ByteOrder.BIG_ENDIAN, ByteOrder.LITTLE_ENDIAN)) {
            byte[] input = jpegWithExif(stored(scene(), n), n, order);
            assertThat(contains(input, "Exif")).as("fixture carries EXIF").isTrue();
            assertThat(ImageProcessor.readExifOrientation(input)).as("tag read, %s", order).isEqualTo(n);

            ImageProcessor processor = new ImageProcessor(new MediaProperties());
            ImagePlan plan = new ImagePlan("t", List.of(new ImagePlan.Rung("jpeg", null, 1080)), false, false, false, false);
            List<ImageProcessor.Variant> out = processor.processAll(input, plan);
            assertThat(out).isNotEmpty();

            for (ImageProcessor.Variant v : out) {
                BufferedImage img = ImageIO.read(new ByteArrayInputStream(v.jpeg()));
                assertThat(img.getWidth()).as("width, orientation %d", n).isEqualTo(W);
                assertThat(img.getHeight()).as("height, orientation %d", n).isEqualTo(H);
                assertThat(red(img.getRGB(8, 6))).as("red block top-start, orientation %d %s", n, order).isTrue();
                assertThat(white(img.getRGB(50, 6))).as("top-end white (not mirrored), orientation %d", n).isTrue();
                assertThat(white(img.getRGB(8, 24))).as("bottom-start white (not upside down), orientation %d", n).isTrue();
                assertThat(contains(v.jpeg(), "Exif")).as("no EXIF left, orientation %d", n).isFalse();
                assertThat(ImageProcessor.readExifOrientation(v.jpeg())).isEqualTo(1);
            }
        }
    }
}
