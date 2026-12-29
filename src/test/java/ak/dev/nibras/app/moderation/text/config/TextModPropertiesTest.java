package ak.dev.nibras.app.moderation.text.config;

import ak.dev.nibras.app.moderation.ModerationProperties;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.ConfigurationPropertySource;
import org.springframework.boot.context.properties.source.ConfigurationPropertySources;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;
import org.springframework.boot.context.properties.bind.PropertySourcesPlaceholdersResolver;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.MutablePropertySources;
import org.springframework.core.env.PropertySource;
import org.springframework.core.io.ClassPathResource;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** Defaults and binding of app.moderation.text.* (a plain Binder, no Spring context, no network, no database). */
class TextModPropertiesTest {

    private static TextModProperties bind(Map<String, String> values) {
        ConfigurationPropertySource source = new MapConfigurationPropertySource(values);
        return new Binder(source).bind("app.moderation.text", TextModProperties.class).orElseGet(TextModProperties::new);
    }

    @Test
    void defaultsAreSafe() {
        TextModProperties p = new TextModProperties();
        assertThat(p.isEnabled()).isTrue();
        assertThat(p.getPreflightBudgetMs()).isEqualTo(700);
        assertThat(p.getChatBudgetMs()).isEqualTo(400);
        assertThat(p.getGuardBudgetMs()).isEqualTo(600);
        assertThat(p.getConnectTimeoutMs()).isLessThan(p.getChatBudgetMs());
        assertThat(p.isSupportCardEnabled()).as("the care card ships off until the owner supplies the support page").isFalse();
        assertThat(p.getInternalKey()).isEmpty();
        assertThat(p.getModelUrl()).startsWith("http://localhost");
        assertThat(p.getLeads()).isEmpty();
        assertThat(p.getChildSafetyReviewers()).isEmpty();
        assertThat(p.getReviewers()).isEmpty();
        assertThat(p.getPurge().isReviews()).isTrue();
        assertThat(p.getPurge().isLegacyCaseText()).as("the purge of the old raw text waits for the owner").isFalse();
    }

    @Test
    void valuesBindFromProperties() {
        Map<String, String> v = new java.util.LinkedHashMap<>();
        v.put("app.moderation.text.enabled", "false");
        v.put("app.moderation.text.model-url", "http://text-model:8090");
        v.put("app.moderation.text.internal-key", "k");
        v.put("app.moderation.text.preflight-budget-ms", "650");
        v.put("app.moderation.text.chat-budget-ms", "350");
        v.put("app.moderation.text.guard-budget-ms", "500");
        v.put("app.moderation.text.support-card-enabled", "true");
        v.put("app.moderation.text.leads", "a,b");
        v.put("app.moderation.text.child-safety-reviewers", "c");
        v.put("app.moderation.text.reviewers.ckb", "x,y");
        v.put("app.moderation.text.purge.legacy-case-text", "true");
        TextModProperties p = bind(v);
        assertThat(p.isEnabled()).isFalse();
        assertThat(p.getModelUrl()).isEqualTo("http://text-model:8090");
        assertThat(p.getInternalKey()).isEqualTo("k");
        assertThat(List.of(p.getPreflightBudgetMs(), p.getChatBudgetMs(), p.getGuardBudgetMs())).containsExactly(650L, 350L, 500L);
        assertThat(p.isSupportCardEnabled()).isTrue();
        assertThat(p.getLeads()).containsExactly("a", "b");
        assertThat(p.getChildSafetyReviewers()).containsExactly("c");
        assertThat(p.getReviewers()).containsEntry("ckb", List.of("x", "y"));
        assertThat(p.getPurge().isLegacyCaseText()).isTrue();
    }

    @Test
    void theOlderModerationBlockIgnoresTheNestedTextKeys() {
        ConfigurationPropertySource source = new MapConfigurationPropertySource(Map.of(
                "app.moderation.enabled", "false",
                "app.moderation.text.enabled", "true",
                "app.moderation.text.leads", "a"));
        ModerationProperties old = new Binder(source).bind("app.moderation", ModerationProperties.class).orElseGet(ModerationProperties::new);
        assertThat(old.isEnabled()).isFalse();
    }

    @Test
    void theRealApplicationYamlBindsAndKeepsTheSafeDefaults() throws Exception {
        MutablePropertySources sources = new MutablePropertySources();
        for (PropertySource<?> ps : new YamlPropertySourceLoader().load("application", new ClassPathResource("application.yaml"))) sources.addLast(ps);
        Binder binder = new Binder(ConfigurationPropertySources.from(sources), new PropertySourcesPlaceholdersResolver(sources));
        TextModProperties p = binder.bind("app.moderation.text", TextModProperties.class).get();
        assertThat(p.isEnabled()).isTrue();
        assertThat(p.getModelUrl()).isEqualTo("http://localhost:8090");
        assertThat(p.getInternalKey()).isEmpty();
        assertThat(List.of(p.getConnectTimeoutMs(), p.getPreflightBudgetMs(), p.getChatBudgetMs(), p.getGuardBudgetMs())).containsExactly(200L, 700L, 400L, 600L);
        assertThat(p.isSupportCardEnabled()).isFalse();
        assertThat(p.getLeads()).isEmpty();
        assertThat(p.getChildSafetyReviewers()).isEmpty();
        assertThat(p.getPurge().isReviews()).isTrue();
        assertThat(p.getPurge().isLegacyCaseText()).isFalse();
        assertThat(p.legacyCaseTextPurgeOn()).as("either spelling of the legacy purge, both off").isFalse();
        assertThat(p.getHashKey()).as("blank here, required by the server in the prod profile").isEmpty();
        assertThat(p.getReviewRetentionDays()).isEqualTo(30);
        assertThat(p.getDecisionRetentionDays()).isEqualTo(365);
        assertThat(p.getLegacyCaseTextRetentionDays()).isEqualTo(30);
        assertThat(p.isRescanEnabled()).isTrue();
        // the older block still binds next to it
        ModerationProperties old = binder.bind("app.moderation", ModerationProperties.class).get();
        assertThat(old.isEnabled()).isTrue();
    }
}
