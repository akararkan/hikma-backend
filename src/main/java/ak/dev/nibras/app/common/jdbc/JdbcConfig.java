package ak.dev.nibras.app.common.jdbc;

import org.springframework.context.annotation.Configuration;
import org.springframework.data.jdbc.repository.config.AbstractJdbcConfiguration;
import org.springframework.data.jdbc.repository.config.EnableJdbcRepositories;

import java.util.ArrayList;
import java.util.List;

/**
 * Spring Data JDBC wiring: repositories under {@code ak.dev.nibras} use
 * {@link NibrasJdbcRepository} as their implementation, results are completed
 * by the aggregate hydrators, and the value types stored as {@code jsonb} get
 * their converters.
 */
@Configuration
@EnableJdbcRepositories(basePackages = "ak.dev.nibras",
        repositoryBaseClass = NibrasJdbcRepository.class,
        repositoryFactoryBeanClass = ak.dev.nibras.app.common.jdbc.hydration.HydratingRepositoryFactoryBean.class)
public class JdbcConfig extends AbstractJdbcConfiguration {

    /** Value types persisted as a jsonb document. */
    private static final Class<?>[] JSONB_TYPES = {
            ak.dev.nibras.app.settings.core.entity.AppearanceSettings.class,
            ak.dev.nibras.app.settings.core.entity.AccessibilitySettings.class,
            ak.dev.nibras.app.settings.core.entity.MessageSettings.class,
            ak.dev.nibras.app.settings.core.entity.MediaSettings.class,
            ak.dev.nibras.app.settings.privacy.entity.PrivacyPolicyDocument.class,
            ak.dev.nibras.app.chat.dto.GroupSettings.class,
            ak.dev.nibras.app.chat.entity.MediaRefList.class,
    };

    @Override
    protected List<?> userConverters() {
        List<Object> converters = new ArrayList<>(JsonbConverters.forTypes(JSONB_TYPES));
        converters.add(new RoleConverters());
        return converters;
    }
}
