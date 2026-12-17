package ak.dev.nibras.app.common.jdbc;

import org.springframework.context.annotation.Configuration;
import org.springframework.data.jdbc.repository.config.AbstractJdbcConfiguration;
import org.springframework.data.jdbc.repository.config.EnableJdbcRepositories;

import java.util.ArrayList;
import java.util.List;

/**
 * Spring Data JDBC wiring: repositories under {@code ak.dev.nibras} use
 * {@link NibrasJdbcRepository} as their implementation, and the value types
 * stored as {@code jsonb} get their converters.
 */
@Configuration
@EnableJdbcRepositories(basePackages = "ak.dev.nibras", repositoryBaseClass = NibrasJdbcRepository.class)
public class JdbcConfig extends AbstractJdbcConfiguration {

    /** Value types persisted as a jsonb document. */
    private static final Class<?>[] JSONB_TYPES = {
    };

    @Override
    protected List<?> userConverters() {
        return new ArrayList<>(JsonbConverters.forTypes(JSONB_TYPES));
    }
}
