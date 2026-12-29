package ak.dev.nibras.app.security;

import ak.dev.nibras.app.user.entity.User;
import ak.dev.nibras.app.user.enums.Role;

import java.util.UUID;

/**
 * Who is looking at a user record: nobody (anonymous), another member, the member themself, or an ADMIN.
 * The user mapper decides what a response may contain from this alone, so a private field (e-mail, role, e-mail
 * verification, anything the account holder or the operator should see but nobody else) can only leave the server
 * through {@link #seesPrivateFieldsOf(UUID)}.
 *
 * <p>Admin sees the account-management fields because moderation and support need them; that is a READ of an
 * account record, never an edit right (docs/security/RBAC.md).</p>
 */
public record ProfileViewer(UUID id, boolean admin) {

    /** No token. Sees exactly what a stranger sees. */
    public static final ProfileViewer ANONYMOUS = new ProfileViewer(null, false);

    public static ProfileViewer of(User user) {
        if (user == null) return ANONYMOUS;
        return new ProfileViewer(user.getId(), user.getRole() == Role.ADMIN);
    }

    /** The viewer of the current request; anonymous when there is no signed-in user (also in background threads). */
    public static ProfileViewer current() {
        return SecurityUtils.getCurrentUser().map(ProfileViewer::of).orElse(ANONYMOUS);
    }

    public boolean anonymous() { return id == null; }

    public boolean isSelf(UUID ownerId) { return id != null && id.equals(ownerId); }

    /** E-mail, role and e-mail verification: the account holder and ADMIN only. */
    public boolean seesPrivateFieldsOf(UUID ownerId) { return admin || isSelf(ownerId); }
}
