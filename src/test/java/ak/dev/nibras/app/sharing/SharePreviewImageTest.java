package ak.dev.nibras.app.sharing;

import org.junit.jupiter.api.Test;

import javax.imageio.ImageIO;
import java.awt.*;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;

import static org.assertj.core.api.Assertions.assertThat;

class SharePreviewImageTest {

    private static BufferedImage read(byte[] png) throws Exception { return ImageIO.read(new ByteArrayInputStream(png)); }

    private static BufferedImage solid(int w, int h, Color c) {
        BufferedImage i = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = i.createGraphics(); g.setColor(c); g.fillRect(0, 0, w, h); g.dispose();
        return i;
    }

    @Test void brandCardIs1200x630AndCarriesNoMedia() throws Exception {
        BufferedImage out = read(SharePreviewImage.brandCard());
        assertThat(out.getWidth()).isEqualTo(1200);
        assertThat(out.getHeight()).isEqualTo(630);
    }

    @Test void aNullOrTinyMediaFallsBackToTheBrandCard() throws Exception {
        assertThat(SharePreviewImage.render(null, true)).isEqualTo(SharePreviewImage.brandCard());
        assertThat(SharePreviewImage.render(solid(1, 1, Color.RED), false)).isEqualTo(SharePreviewImage.brandCard());
    }

    @Test void aPortraitImageIsShownWholeNotCropped() throws Exception {
        // 200×800 red: Fit ⇒ a tall red column in the middle with the backdrop on both sides; nothing red at the far edges.
        BufferedImage out = read(SharePreviewImage.render(solid(200, 800, Color.RED), false));
        assertThat(out.getWidth()).isEqualTo(1200);
        Color center = new Color(out.getRGB(600, 315));
        assertThat(center.getRed()).isGreaterThan(200);
        assertThat(center.getGreen()).isLessThan(60);
        Color edge = new Color(out.getRGB(10, 315));
        assertThat(edge.getRed()).as("backdrop, not the photo").isLessThan(150);
        // the whole height of the column is used: just inside the top padding is still the photo
        Color top = new Color(out.getRGB(600, 30));
        assertThat(top.getRed()).isGreaterThan(200);
    }

    @Test void aLandscapeImageIsShownWholeToo() throws Exception {
        BufferedImage out = read(SharePreviewImage.render(solid(1600, 400, Color.GREEN), false));
        Color left = new Color(out.getRGB(30, 315));
        assertThat(left.getGreen()).isGreaterThan(150);
        Color above = new Color(out.getRGB(600, 100));
        assertThat(above.getGreen()).as("letterbox backdrop above a wide image").isLessThan(150);
    }
}
