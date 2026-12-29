package ak.dev.nibras.app.common.web;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.lang.NonNull;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.filter.ShallowEtagHeaderFilter;

import java.io.IOException;
import java.util.Map;

/**
 * Validators and short lifetimes for the few GET endpoints whose answer is the same for every viewer and changes
 * rarely (topic taxonomy, UI strings, report reasons, upload limits). The app then revalidates with
 * {@code If-None-Match} and gets a 304 with no body instead of the full JSON on every screen open (perf brief §5.2).
 *
 * <p>Deliberately a short ALLOW-LIST: nothing viewer-specific (feeds, counts, profiles) and nothing that must be
 * fresh may be cached here. Lists that differ per user are never added. {@code public} is used only where an
 * anonymous caller gets the identical answer; the rest are {@code private}.</p>
 */
@Configuration
public class StaticResponseCacheConfig {

    /** path → Cache-Control. */
    static final Map<String, String> RULES = Map.of(
            "/api/v1/topics", "public, max-age=300",
            "/api/v1/feed/i18n", "public, max-age=300",
            "/api/v1/reels/report-reasons", "private, max-age=300",
            "/api/v1/media/videos/limits", "private, max-age=300");

    @Bean
    public FilterRegistrationBean<ShallowEtagHeaderFilter> staticEtagFilter() {
        FilterRegistrationBean<ShallowEtagHeaderFilter> reg = new FilterRegistrationBean<>(new ShallowEtagHeaderFilter());
        reg.setName("staticEtagFilter");
        reg.setUrlPatterns(java.util.List.copyOf(RULES.keySet()));
        reg.setOrder(Ordered.LOWEST_PRECEDENCE - 10);
        return reg;
    }

    @Bean
    public FilterRegistrationBean<OncePerRequestFilter> staticCacheControlFilter() {
        OncePerRequestFilter f = new OncePerRequestFilter() {
            @Override
            protected void doFilterInternal(@NonNull HttpServletRequest req, @NonNull HttpServletResponse res,
                                            @NonNull FilterChain chain) throws ServletException, IOException {
                String rule = "GET".equals(req.getMethod()) ? RULES.get(req.getRequestURI()) : null;
                if (rule != null) res.setHeader("Cache-Control", rule);
                chain.doFilter(req, res);
            }
        };
        FilterRegistrationBean<OncePerRequestFilter> reg = new FilterRegistrationBean<>(f);
        reg.setName("staticCacheControlFilter");
        reg.setUrlPatterns(java.util.List.copyOf(RULES.keySet()));
        reg.setOrder(Ordered.LOWEST_PRECEDENCE - 20);
        return reg;
    }
}
