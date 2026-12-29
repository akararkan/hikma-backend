package ak.dev.nibras.app.media.image;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** The quality-metric reconciliation: Spring sends targets in the scale of the metric that actually runs. */
class ImageQualityConfigTest {

    @Test @DisplayName("defaults: the worker-verified metric (ssim) with SSIM-scale targets; SSIMULACRA2-scale targets kept apart")
    void defaults() {
        var q = new ImageOptimizationProperties().getQuality();
        assertThat(q.getMetric()).isEqualTo("ssim");
        assertThat(q.getSsimTargets()).containsKeys("thumb", "thumb2x", "small", "medium", "large", "full", "share");
        assertThat(q.getSsimTargets().values()).allSatisfy(t -> assertThat(t).isBetween(0.5, 1.0));
        assertThat(q.getTargets().values()).allSatisfy(t -> assertThat(t).isGreaterThan(1));         // 0–100 scale
    }

    @Test @DisplayName("the worker slice carries BOTH target maps and the requested metric")
    @SuppressWarnings("unchecked")
    void workerConfigCarriesBoth() {
        var q = (Map<String, Object>) new ImageOptimizationProperties().workerConfig().get("quality");
        assertThat(q.get("metric")).isEqualTo("ssim");
        assertThat((Map<String, Object>) q.get("ssimTargets")).containsEntry("medium", 0.955);
        assertThat((Map<String, Object>) q.get("targets")).containsEntry("medium", 70);
    }

    @Test @DisplayName("the config hash changes when SSIM targets change (new targets ⇒ new output ⇒ new job identity) and is stable otherwise")
    void hashTracksSsimTargets() {
        var a = new ImageOptimizationProperties();
        var b = new ImageOptimizationProperties();
        assertThat(a.configHash()).isEqualTo(b.configHash());
        b.getQuality().getSsimTargets().put("medium", 0.97);
        assertThat(b.configHash()).isNotEqualTo(a.configHash());
        var c = new ImageOptimizationProperties();
        c.getQuality().setMetric("ssimulacra2");
        assertThat(c.configHash()).isNotEqualTo(a.configHash());
    }

    @Test @DisplayName("YAML/env binding: nibras.images.quality.metric and ssim-targets override the defaults (relaxed names)")
    void binds() {
        var src = new MapConfigurationPropertySource(Map.of(
                "nibras.images.quality.metric", "ssimulacra2",
                "nibras.images.quality.ssim-targets.medium", "0.97",
                "nibras.images.quality.targets.medium", "72"));
        var p = new Binder(src).bind("nibras.images", ImageOptimizationProperties.class).get();
        assertThat(p.getQuality().getMetric()).isEqualTo("ssimulacra2");
        assertThat(p.getQuality().getSsimTargets().get("medium")).isEqualTo(0.97);
        assertThat(p.getQuality().getTargets().get("medium")).isEqualTo(72);
        assertThat(p.getQuality().getSsimTargets()).containsKey("large");                           // untouched defaults survive
    }
}
