package ak.dev.nibras.app.moderation.safety;

import jakarta.annotation.PostConstruct;
import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * {@code nibras.moderation.fusion.*}: every threshold, per-surface switch and owner-policy cell of spec §6 as
 * configuration (rule 5). Defaults are the spec's uncalibrated starting values. {@link #toConfig()} produces the
 * immutable snapshot the pure evaluator uses; building it at startup makes an inconsistent file fail startup.
 */
@Component
@Getter
@Setter
@ConfigurationProperties(prefix = "nibras.moderation.fusion")
public class FusionProperties {

    private int version = 1;
    /** First model SEXUAL bands (spec §6.1 uncalibrated: 0.20 / 0.50 / 0.80). */
    private Edges firstModel = new Edges(0.20, 0.50, 0.80);
    /** ShieldGemma 2 per category (0.30 / 0.60 / 0.85). Keys: SEXUAL, DANGEROUS, VIOLENCE. */
    private Map<Category, Edges> sg2 = new EnumMap<>(Category.class);
    /** Per-surface switches and calibration overrides, keyed by MediaSurface.configKey(). */
    private Map<String, SurfaceProps> surfaces = new HashMap<>();
    /** Applied to a surface with no entry; also the base the entries start from. */
    private SurfaceProps defaults = new SurfaceProps();
    /** Owner policy matrix §6.4: category → band → ALLOW | REVIEW | BLOCK. Unset cells keep the spec defaults. */
    private Map<Category, Map<Band, CategoryAction>> categoryActions = new EnumMap<>(Category.class);
    /** {@code sg2-auto-reject-categories}: default EMPTY. Needs an explicit owner decision + confirmed calibration. */
    private List<Category> sg2AutoRejectCategories = new ArrayList<>();

    @Getter @Setter
    public static class Edges {
        private double uncertain, high, veryHigh;
        public Edges() { }
        public Edges(double u, double h, double v) { uncertain = u; high = h; veryHigh = v; }
        Thresholds toThresholds() { return new Thresholds(uncertain, high, veryHigh); }
    }

    @Getter @Setter
    public static class SurfaceProps {
        private Boolean sg2CanClearUncertain;
        private Boolean approveLowUncertain;
        private Boolean autoRejectOnHighHigh;
        private CategoryAction uncertainOtherAction;
        private Edges firstModel;
        private Map<Category, Edges> sg2 = new EnumMap<>(Category.class);
    }

    public FusionConfig toConfig() {
        Map<Category, Thresholds> g = new EnumMap<>(Category.class);
        sg2.forEach((c, e) -> g.put(c, e.toThresholds()));
        SurfaceRule base = rule(defaults, SurfaceRule.defaults());
        Map<String, SurfaceRule> s = new HashMap<>();
        surfaces.forEach((k, v) -> s.put(k, rule(v, base)));
        return new FusionConfig(version, firstModel.toThresholds(), g, base, s, categoryActions, new java.util.HashSet<>(sg2AutoRejectCategories));
    }

    private static SurfaceRule rule(SurfaceProps p, SurfaceRule base) {
        Map<Category, Thresholds> t = new EnumMap<>(Category.class);
        p.sg2.forEach((c, e) -> t.put(c, e.toThresholds()));
        return new SurfaceRule(
                p.sg2CanClearUncertain != null ? p.sg2CanClearUncertain : base.canClearUncertain(),
                p.approveLowUncertain != null ? p.approveLowUncertain : base.approveLowUncertain(),
                p.autoRejectOnHighHigh != null ? p.autoRejectOnHighHigh : base.autoRejectOnHighHigh(),
                p.uncertainOtherAction != null ? p.uncertainOtherAction : base.uncertainOtherAction(),
                base.sg2Required(),
                p.firstModel != null ? p.firstModel.toThresholds() : base.firstThresholds(),
                t.isEmpty() ? base.sg2Thresholds() : t);
    }

    @PostConstruct
    void validate() {
        toConfig();   // throws IllegalArgumentException on inconsistent thresholds / BLOCK without owner opt-in
    }
}
