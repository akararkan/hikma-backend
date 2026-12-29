package ak.dev.nibras.app.media.video;

import java.awt.image.BufferedImage;

/**
 * Scores a poster candidate (spec §9): reject black frames, prefer the sharpest well-exposed one. Pure pixel maths on a
 * decoded frame — luma mean for exposure, variance of a Laplacian for sharpness (blurry / mid-transition frames score low).
 */
public final class PosterPicker {

    private PosterPicker() { }

    public record Score(double meanLuma, double sharpness, double exposurePenalty) {
        public double value(double blackLumaMax) {
            if (meanLuma < blackLumaMax) return -1.0 + meanLuma / 1000.0;            // black frames lose to anything else
            return sharpness * (1.0 - exposurePenalty);
        }
    }

    public static Score score(BufferedImage img) {
        int w = img.getWidth(), h = img.getHeight();
        // work on a ≤ 320 px grid: enough to tell sharp from soft, cheap enough for a dozen candidates
        int step = Math.max(1, Math.max(w, h) / 320);
        int gw = Math.max(3, w / step), gh = Math.max(3, h / step);
        double[][] y = new double[gh][gw];
        double sum = 0;
        for (int j = 0; j < gh; j++) for (int i = 0; i < gw; i++) {
            int rgb = img.getRGB(Math.min(w - 1, i * step), Math.min(h - 1, j * step));
            double l = 0.299 * ((rgb >> 16) & 255) + 0.587 * ((rgb >> 8) & 255) + 0.114 * (rgb & 255);
            y[j][i] = l; sum += l;
        }
        double mean = sum / (gw * gh);
        double lapSum = 0, lapSq = 0; long n = 0;
        for (int j = 1; j < gh - 1; j++) for (int i = 1; i < gw - 1; i++) {
            double lap = 4 * y[j][i] - y[j - 1][i] - y[j + 1][i] - y[j][i - 1] - y[j][i + 1];
            lapSum += lap; lapSq += lap * lap; n++;
        }
        double var = n == 0 ? 0 : lapSq / n - Math.pow(lapSum / n, 2);
        // clipped highlights or crushed shadows are poor posters even when sharp
        double penalty = mean > 235 ? Math.min(0.8, (mean - 235) / 20.0) : mean < 40 ? Math.min(0.6, (40 - mean) / 60.0) : 0.0;
        return new Score(mean, var, penalty);
    }
}
