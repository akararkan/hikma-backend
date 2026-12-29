package ak.dev.nibras.app.signup;

import lombok.RequiredArgsConstructor;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

import java.util.Arrays;
import java.util.Collection;
import java.util.Locale;
import java.util.Set;

/**
 * {@code app.signup.dev-echo-code} (the one-time code in a response header) is for a developer's own machine. The application stops at start-up
 * when it is on unless BOTH hold: the database is on this machine, and the active profiles are either none or only {@code dev}, {@code local}
 * or {@code test}. Any other profile (prod, production, staging, or one nobody has heard of) refuses.
 */
@Component
@RequiredArgsConstructor
public class DevEchoGuard {

    static final Set<String> ALLOWED_PROFILES = Set.of("dev", "local", "test");

    private final SignupProperties props;
    private final Environment env;

    @EventListener(ApplicationReadyEvent.class)
    public void check() {
        if (!props.isDevEchoCode()) return;
        String url = env.getProperty("spring.datasource.url", "");
        if (!allowed(url, Arrays.asList(env.getActiveProfiles()))) {
            throw new IllegalStateException("app.signup.dev-echo-code is only allowed with a local database and no profile or only the dev, local or test profile");
        }
    }

    /** True when the one-time code may be echoed: a local database and (no active profile, or only allow-listed ones). */
    static boolean allowed(String datasourceUrl, Collection<String> activeProfiles) {
        String url = datasourceUrl == null ? "" : datasourceUrl;
        boolean localDb = url.contains("//localhost") || url.contains("//127.0.0.1") || url.contains("//[::1]");
        if (!localDb) return false;
        for (String p : activeProfiles) {
            if (!ALLOWED_PROFILES.contains(p == null ? "" : p.toLowerCase(Locale.ROOT))) return false;
        }
        return true;
    }
}
