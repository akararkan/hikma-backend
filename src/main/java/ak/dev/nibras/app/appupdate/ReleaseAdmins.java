package ak.dev.nibras.app.appupdate;

import ak.dev.nibras.app.user.entity.User;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Component;

import java.util.Arrays;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Who may change the app version policy (BRIEF decision D13: two named admins, "role APP_RELEASE_ADMIN").
 *
 * <p>This code base has exactly two roles (USER, ADMIN; docs/security/RBAC.md) and the chain already requires ADMIN on {@code /api/v1/admin/**}.
 * A third enum value would ripple through the role converters, the tokens and the RBAC scan tests, so APP_RELEASE_ADMIN is a NAMED ALLOW-LIST on top of
 * ADMIN: {@code app.update.release-admins} (env {@code APP_UPDATE_RELEASE_ADMINS}), usernames or emails, comma separated. Empty means every ADMIN
 * (the repo's convention for admin operations). A listed name that is not an ADMIN gets nothing: the chain refuses first.</p>
 */
@Component("appReleaseAdmins")
public class ReleaseAdmins {

    private final Set<String> names;

    public ReleaseAdmins(@Value("${app.update.release-admins:}") String csv) {
        this.names = Arrays.stream(csv.split(",")).map(s -> s.trim().toLowerCase(Locale.ROOT)).filter(s -> !s.isEmpty()).collect(Collectors.toUnmodifiableSet());
    }

    public boolean restricted() {
        return !names.isEmpty();
    }

    /** Used from {@code @PreAuthorize}. */
    public boolean allowed(Authentication auth) {
        if (auth == null || !auth.isAuthenticated()) return false;
        if (names.isEmpty()) return true;
        if (names.contains(String.valueOf(auth.getName()).toLowerCase(Locale.ROOT))) return true;
        if (auth.getPrincipal() instanceof User u) {
            return (u.getUsername() != null && names.contains(u.getUsername().toLowerCase(Locale.ROOT)))
                    || (u.getEmail() != null && names.contains(u.getEmail().toLowerCase(Locale.ROOT)));
        }
        return false;
    }
}
