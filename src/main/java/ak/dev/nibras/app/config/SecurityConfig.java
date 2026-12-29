package ak.dev.nibras.app.config;

import ak.dev.nibras.app.security.jwt.JwtAccessDeniedHandler;
import ak.dev.nibras.app.security.jwt.JwtAuthenticationEntryPoint;
import ak.dev.nibras.app.security.jwt.JwtAuthenticationFilter;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.AuthenticationProvider;
import org.springframework.security.authentication.dao.DaoAuthenticationProvider;
import org.springframework.security.config.annotation.authentication.configuration.AuthenticationConfiguration;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.access.hierarchicalroles.RoleHierarchy;
import org.springframework.security.access.hierarchicalroles.RoleHierarchyImpl;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.CorsConfigurationSource;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

@Slf4j
@Configuration
@EnableWebSecurity
@RequiredArgsConstructor
public class SecurityConfig {

    /**
     * Method security (@PreAuthorize enforcement) is ON by default. The whole
     * authorization surface of this app is annotation-driven — over a hundred
     * {@code @PreAuthorize} rules on the controllers — so this nested config
     * is what actually locks the API down. Set {@code app.security.permit-all=true}
     * (env var SECURITY_PERMIT_ALL) only for throwaway local testing where you
     * want annotations ignored; it must never be set in production.
     */
    @Configuration
    @ConditionalOnProperty(name = "app.security.permit-all", havingValue = "false", matchIfMissing = true)
    @EnableMethodSecurity
    public static class MethodSecurityConfig {
    }

    /**
     * Role hierarchy: {@code ROLE_ADMIN > ROLE_USER}. An ADMIN satisfies {@code hasRole('USER')} (so the
     * operator can use the app like any member) but the hierarchy confers NO content-editing power: whether
     * someone may edit a piece of content is decided per item by
     * {@link ak.dev.nibras.app.common.security.ContentAccessPolicy} (owner only), never by role.
     * Picked up automatically by both the {@code @PreAuthorize} expression handler and
     * {@code authorizeHttpRequests}.
     */
    @Bean
    static RoleHierarchy roleHierarchy() {
        return RoleHierarchyImpl.fromHierarchy(ROLE_HIERARCHY);
    }

    static final String ROLE_HIERARCHY = """
            ROLE_ADMIN > ROLE_USER
            """;

    private final JwtAuthenticationFilter jwtAuthFilter;
    private final JwtAuthenticationEntryPoint jwtEntryPoint;
    private final JwtAccessDeniedHandler jwtAccessDeniedHandler;
    private final UserDetailsService userDetailsService;
    private final CorsOrigins corsOrigins;

    @Value("${app.security.permit-all:false}")
    private boolean permitAll;

    @Bean
    public SecurityFilterChain securityFilterChain(HttpSecurity http) throws Exception {

        if (permitAll) {
            log.warn("IRC Security Filter Chain — app.security.permit-all=true: "
                    + "@PreAuthorize enforcement is OFF. Local testing only — never set in production.");
        } else {
            log.info("IRC Security Filter Chain — method security ON (@PreAuthorize enforced).");
        }

        http
                .cors(cors -> cors.configurationSource(corsConfigurationSource()))
                .csrf(AbstractHttpConfigurer::disable)
                .formLogin(AbstractHttpConfigurer::disable)
                .httpBasic(AbstractHttpConfigurer::disable)
                .sessionManagement(sm -> sm.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .exceptionHandling(ex -> ex
                        .authenticationEntryPoint(jwtEntryPoint)
                        .accessDeniedHandler(jwtAccessDeniedHandler))

                // Endpoint-level authorization lives on the controllers as
                // @PreAuthorize annotations (enforced by MethodSecurityConfig
                // above). The chain stays permissive so optional-auth endpoints
                // (anonymous view counts, public profiles, who-to-follow) keep
                // working — with one belt-and-braces rule: admin routes require
                // the ADMIN role at the chain level too, so a forgotten
                // annotation can never expose them.
                .authorizeHttpRequests(auth -> {
                    if (!permitAll) {
                        // Two roles only (USER, ADMIN): every admin route is ADMIN-only at the chain
                        // level, so a forgotten @PreAuthorize can never expose one.
                        auth.requestMatchers("/api/v1/admin/**").hasRole("ADMIN");
                    }
                    // Guest mode D7: the public report form is the one write that needs no token (no cookie, no session: nothing for CSRF to protect).
                    auth.requestMatchers(org.springframework.http.HttpMethod.POST, "/api/v1/public/reports").permitAll();
                    auth.anyRequest().permitAll();
                })

                // JWT filter enabled so SecurityContext is populated from Bearer tokens.
                .addFilterBefore(jwtAuthFilter, UsernamePasswordAuthenticationFilter.class);

        return http.build();
    }

    @Bean
    public PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder(12);
    }

    @Bean
    public AuthenticationProvider authenticationProvider() {
        DaoAuthenticationProvider provider = new DaoAuthenticationProvider(userDetailsService);
        provider.setPasswordEncoder(passwordEncoder());
        // Collapse "user not found" into BadCredentials so login responses
        // can't be used to enumerate which emails are registered.
        provider.setHideUserNotFoundExceptions(true);
        return provider;
    }

    @Bean
    public AuthenticationManager authenticationManager(AuthenticationConfiguration config) throws Exception {
        return config.getAuthenticationManager();
    }

    @Bean
    public CorsConfigurationSource corsConfigurationSource() {
        CorsConfiguration config = new CorsConfiguration();

        List<String> origins = corsOrigins.allowedOrigins();
        log.info("CORS allowed origins: {}", origins);

        config.setAllowedOrigins(origins);
        // LAN dev: phones/tablets hitting the Vite/Next dev server over WiFi.
        // Patterns are required because `allowCredentials=true` forbids "*" in
        // setAllowedOrigins but works fine with setAllowedOriginPatterns.
        config.setAllowedOriginPatterns(List.of(
                "http://192.168.*.*:5173", "http://192.168.*.*:5174", "http://192.168.*.*:3000",
                "http://10.*.*.*:5173",    "http://10.*.*.*:5174",    "http://10.*.*.*:3000"
        ));
        config.setAllowedMethods(List.of("GET", "POST", "PUT", "PATCH", "DELETE", "OPTIONS"));
        config.setAllowedHeaders(List.of("*"));
        config.setExposedHeaders(List.of("Authorization", "Set-Cookie", "Content-Disposition",
                "X-Request-Id", "Server-Timing", "ETag", "Idempotent-Replay"));   // readable by the web client (perf logging)
        // Required for cookie-based auth + the IRC_TOKEN refresh flow.
        // Note: with credentials=true the CORS spec FORBIDS "*" for origin,
        // which is exactly why we use the exact allowlist above.
        config.setAllowCredentials(true);
        config.setMaxAge(3600L);

        UrlBasedCorsConfigurationSource source = new UrlBasedCorsConfigurationSource();
        // Guest mode: the public API is read only. CORS allows GET (and HEAD / the preflight) from the web origins and nothing else, so no
        // browser can even preflight a write against it. Registered BEFORE "/**": the first matching pattern wins.
        CorsConfiguration pub = new CorsConfiguration();
        pub.setAllowedOrigins(origins);
        pub.setAllowedOriginPatterns(config.getAllowedOriginPatterns());
        pub.setAllowedMethods(List.of("GET", "HEAD", "OPTIONS"));
        pub.setAllowedHeaders(List.of("X-Guest-Id", "Accept", "Accept-Language", "Content-Type", "If-None-Match"));
        pub.setExposedHeaders(List.of("Retry-After", "X-Request-Id", "ETag"));
        pub.setAllowCredentials(true);
        pub.setMaxAge(3600L);
        // The report form: POST from the web origins, on this exact path only, no credentials (it never needs a cookie). Registered first.
        CorsConfiguration report = new CorsConfiguration();
        report.setAllowedOrigins(origins);
        report.setAllowedOriginPatterns(config.getAllowedOriginPatterns());
        report.setAllowedMethods(List.of("POST", "OPTIONS"));
        report.setAllowedHeaders(List.of("X-Guest-Id", "Accept", "Content-Type"));
        report.setExposedHeaders(List.of("Retry-After", "X-Request-Id"));
        report.setAllowCredentials(false);
        report.setMaxAge(3600L);
        source.registerCorsConfiguration("/api/v1/public/reports", report);
        source.registerCorsConfiguration("/api/v1/public/**", pub);
        source.registerCorsConfiguration("/**", config);
        return source;
    }
}
