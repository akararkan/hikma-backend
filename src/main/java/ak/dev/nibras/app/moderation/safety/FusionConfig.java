package ak.dev.nibras.app.moderation.safety;

import java.util.EnumMap;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;

/**
 * Immutable, framework-free snapshot of everything {@link FusionPolicyEvaluator} needs. Built from
 * {@code nibras.moderation.fusion.*} by {@link FusionProperties#toConfig()}; tests build it directly.
 */
public final class FusionConfig {

    public static final Thresholds DEFAULT_FIRST = new Thresholds(0.20, 0.50, 0.80);
    public static final Thresholds DEFAULT_SG2 = new Thresholds(0.30, 0.60, 0.85);

    private final int version;
    private final Thresholds first;
    private final Map<Category, Thresholds> sg2;
    private final SurfaceRule defaultRule;
    private final Map<String, SurfaceRule> surfaces;
    private final Map<Category, Map<Band, CategoryAction>> matrix;
    private final Set<Category> autoReject;

    public FusionConfig(int version, Thresholds first, Map<Category, Thresholds> sg2, SurfaceRule defaultRule,
                        Map<String, SurfaceRule> surfaces, Map<Category, Map<Band, CategoryAction>> matrix,
                        Set<Category> autoReject) {
        this.version = version;
        this.first = first == null ? DEFAULT_FIRST : first;
        Map<Category, Thresholds> t = new EnumMap<>(Category.class);
        for (Category c : Category.values()) t.put(c, DEFAULT_SG2);
        if (sg2 != null) t.putAll(sg2);
        this.sg2 = t;
        this.defaultRule = defaultRule == null ? SurfaceRule.defaults() : defaultRule;
        this.surfaces = surfaces == null ? Map.of() : Map.copyOf(surfaces);
        Map<Category, Map<Band, CategoryAction>> m = defaultMatrix();
        if (matrix != null) matrix.forEach((c, row) -> m.get(c).putAll(row));
        this.matrix = m;
        this.autoReject = autoReject == null || autoReject.isEmpty() ? Set.of() : Set.copyOf(EnumSet.copyOf(autoReject));
        validate();
    }

    /** Spec defaults: nothing auto-rejects on a single model, violence / dangerous go to humans from HIGH. */
    public static FusionConfig defaults() {
        return new FusionConfig(1, null, null, SurfaceRule.defaults(), Map.of(), null, Set.of());
    }

    static Map<Category, Map<Band, CategoryAction>> defaultMatrix() {
        Map<Category, Map<Band, CategoryAction>> m = new EnumMap<>(Category.class);
        for (Category c : Category.values()) {
            Map<Band, CategoryAction> row = new EnumMap<>(Band.class);
            row.put(Band.LOW, CategoryAction.ALLOW);
            row.put(Band.UNCERTAIN, CategoryAction.ALLOW);
            row.put(Band.HIGH, CategoryAction.REVIEW);
            row.put(Band.VERY_HIGH, CategoryAction.REVIEW);
            m.put(c, row);
        }
        return m;
    }

    /** BLOCK is an owner decision tied to a calibration result (spec §6.3): without it in the auto-reject set, startup fails. */
    private void validate() {
        matrix.forEach((c, row) -> row.forEach((b, a) -> {
            if (a == CategoryAction.BLOCK && !autoReject.contains(c)) {
                throw new IllegalArgumentException("category-actions.%s.%s = BLOCK requires %s in auto-reject-categories (an explicit owner decision)"
                        .formatted(c, b, c));
            }
            if (b == Band.LOW && a != CategoryAction.ALLOW) {
                throw new IllegalArgumentException("category-actions.%s.LOW must be ALLOW".formatted(c));
            }
        }));
    }

    public int version() { return version; }
    public Set<Category> autoRejectCategories() { return autoReject; }

    public SurfaceRule rule(String surface) {
        return surface == null ? defaultRule : surfaces.getOrDefault(surface, defaultRule);
    }

    public Thresholds firstThresholds(String surface) {
        Thresholds t = rule(surface).firstThresholds();
        return t != null ? t : first;
    }

    public Thresholds sg2Thresholds(String surface, Category c) {
        Thresholds t = rule(surface).sg2Thresholds().get(c);
        return t != null ? t : sg2.get(c);
    }

    public CategoryAction action(Category c, Band b) { return matrix.get(c).get(b); }

    /** Snapshot of the knobs for storage next to a decision (so a stored result explains itself). */
    public Map<String, Object> describe(String surface) {
        Map<String, Object> out = new HashMap<>();
        out.put("fusionVersion", version);
        out.put("first", firstThresholds(surface));
        Map<String, Object> s = new HashMap<>();
        for (Category c : Category.values()) s.put(c.name(), sg2Thresholds(surface, c));
        out.put("sg2", s);
        SurfaceRule r = rule(surface);
        out.put("canClearUncertain", r.canClearUncertain());
        out.put("approveLowUncertain", r.approveLowUncertain());
        out.put("autoRejectOnHighHigh", r.autoRejectOnHighHigh());
        out.put("autoRejectCategories", autoReject.stream().map(Enum::name).sorted().toList());
        return out;
    }
}
