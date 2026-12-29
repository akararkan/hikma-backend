package ak.dev.nibras.app.moderation.safety;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.config.YamlPropertiesFactoryBean;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.ConfigurationPropertySources;
import org.springframework.core.env.PropertiesPropertySource;
import org.springframework.core.io.ClassPathResource;

import java.util.List;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.*;

/** Startup validation (spec §4.2) and a check that the SHIPPED application.yaml actually binds. */
class ShieldGemmaPropertiesTest {

    private static ShieldGemmaProperties ok(SafetyMode mode) {
        ShieldGemmaProperties p = new ShieldGemmaProperties();
        p.setEnabled(true);
        p.setMode(mode);
        p.setApiKey("secret");
        return p;
    }

    @Test
    void defaultsAreInertAndValid() {
        ShieldGemmaProperties p = new ShieldGemmaProperties();
        assertFalse(p.isEnabled());
        assertEquals(SafetyMode.SHADOW, p.getMode());
        assertFalse(p.active());
        assertDoesNotThrow(p::validate);
    }

    @Test
    void anEnforcingModeWithTheServiceDisabledFailsStartup() {
        for (SafetyMode m : new SafetyMode[]{SafetyMode.ESCALATION, SafetyMode.FULL}) {
            ShieldGemmaProperties p = ok(m);
            p.setEnabled(false);
            IllegalStateException e = assertThrows(IllegalStateException.class, p::validate);
            assertTrue(e.getMessage().contains("enabled=true"), e.getMessage());
        }
    }

    @Test
    void enforcingModesNeedAnApiKeyAndAUrl() {
        ShieldGemmaProperties p = ok(SafetyMode.FULL);
        p.setApiKey("");
        assertThrows(IllegalStateException.class, p::validate);
        ShieldGemmaProperties q = ok(SafetyMode.FULL);
        q.setBaseUrl(" ");
        assertThrows(IllegalStateException.class, q::validate);
        assertDoesNotThrow(ok(SafetyMode.FULL)::validate);
    }

    @Test
    void outOfRangeAndInconsistentValuesAreRejected() {
        ShieldGemmaProperties a = ok(SafetyMode.SHADOW); a.setShadowSampleRate(1.5);
        assertThrows(IllegalStateException.class, a::validate);
        ShieldGemmaProperties b = ok(SafetyMode.SHADOW); b.setMonitoringSampleRate(-0.1);
        assertThrows(IllegalStateException.class, b::validate);
        ShieldGemmaProperties c = ok(SafetyMode.SHADOW); c.setMaxInflight(0);
        assertThrows(IllegalStateException.class, c::validate);
        ShieldGemmaProperties d = ok(SafetyMode.SHADOW); d.setMaxImagesPerRequest(9);
        assertThrows(IllegalStateException.class, d::validate);
        ShieldGemmaProperties e = ok(SafetyMode.SHADOW); e.getVideo().setSustainedFrames(99);
        assertThrows(IllegalStateException.class, e::validate);
        ShieldGemmaProperties f = ok(SafetyMode.SHADOW); f.setSkipSurfaces(List.of("avatar"));
        assertThrows(IllegalStateException.class, f::validate, "a surface cannot be both required and skipped");
    }

    @Test
    void fusionPropertiesRejectUnorderedThresholdsAndUnapprovedBlock() {
        FusionProperties fp = new FusionProperties();
        fp.setFirstModel(new FusionProperties.Edges(0.6, 0.5, 0.8));
        assertThrows(IllegalArgumentException.class, fp::validate);
        FusionProperties block = new FusionProperties();
        block.getCategoryActions().put(Category.VIOLENCE, new java.util.EnumMap<>(java.util.Map.of(Band.VERY_HIGH, CategoryAction.BLOCK)));
        assertThrows(IllegalArgumentException.class, block::validate, "BLOCK without auto-reject opt-in");
        block.getSg2AutoRejectCategories().add(Category.VIOLENCE);
        assertDoesNotThrow(block::validate);
    }

    /** The real application.yaml must bind to the property classes — relaxed-name typos would otherwise fail silently. */
    @Test
    void shippedYamlBindsAndYieldsSpecDefaults() {
        YamlPropertiesFactoryBean y = new YamlPropertiesFactoryBean();
        y.setResources(new ClassPathResource("application.yaml"));
        Properties raw = y.getObject();
        Properties filtered = new Properties();
        raw.forEach((k, v) -> { if (String.valueOf(k).startsWith("nibras.moderation.")) filtered.put(k, resolve(String.valueOf(v))); });
        Binder binder = new Binder(ConfigurationPropertySources.from(new PropertiesPropertySource("t", filtered)));

        ShieldGemmaProperties sg = binder.bind("nibras.moderation.shieldgemma", Bindable.of(ShieldGemmaProperties.class)).get();
        assertFalse(sg.isEnabled(), "must ship disabled");
        assertEquals(SafetyMode.SHADOW, sg.getMode());
        assertEquals(DegradedMode.HOLD, sg.getDegradedMode());
        assertEquals(1, sg.getMaxInflight());
        assertTrue(sg.getRequiredSurfaces().containsAll(List.of("avatar", "profile-cover")));
        assertDoesNotThrow(sg::validate);

        FusionProperties fu = binder.bind("nibras.moderation.fusion", Bindable.of(FusionProperties.class)).get();
        FusionConfig cfg = fu.toConfig();
        assertEquals(1, cfg.version());
        assertEquals(new Thresholds(0.20, 0.50, 0.80), cfg.firstThresholds("post-media"));
        assertEquals(new Thresholds(0.30, 0.60, 0.85), cfg.sg2Thresholds("post-media", Category.VIOLENCE));
        assertTrue(cfg.autoRejectCategories().isEmpty(), "auto-reject must be empty by default");
        assertFalse(cfg.rule("avatar").canClearUncertain(), "second opinion must not clear uncertain on avatars");
        assertEquals(CategoryAction.REVIEW, cfg.rule("avatar").uncertainOtherAction());
        assertEquals(CategoryAction.ALLOW, cfg.rule("post-media").uncertainOtherAction());
    }

    /** Resolves "${NAME:default}" placeholders to their default, as Spring would with no env set. */
    private static String resolve(String v) {
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("\\$\\{[A-Z0-9_]+:?([^}]*)}").matcher(v);
        return m.replaceAll(r -> java.util.regex.Matcher.quoteReplacement(r.group(1)));
    }
}
