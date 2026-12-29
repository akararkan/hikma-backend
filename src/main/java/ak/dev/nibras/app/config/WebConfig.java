package ak.dev.nibras.app.config;

import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * MVC-level config. CORS is handled exclusively by
 * {@link SecurityConfig#corsConfigurationSource()} so that there is
 * only one source of truth for allowed origins/methods/headers.
 */
@Configuration
@lombok.RequiredArgsConstructor
public class WebConfig implements WebMvcConfigurer {
    // CORS is configured in SecurityConfig — do NOT add addCorsMappings here
    // to avoid conflicts with the Spring Security CORS filter.

    private final ak.dev.nibras.app.settings.safety.sanction.PostingRestrictionGuard postingRestrictionGuard;

    @Override
    public void addInterceptors(org.springframework.web.servlet.config.annotation.InterceptorRegistry registry) {
        registry.addInterceptor(postingRestrictionGuard).addPathPatterns("/api/v1/**");
    }
}