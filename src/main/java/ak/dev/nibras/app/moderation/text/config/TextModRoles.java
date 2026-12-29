package ak.dev.nibras.app.moderation.text.config;

import ak.dev.nibras.app.user.entity.User;
import ak.dev.nibras.app.user.enums.Role;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Who may do what in the text-moderation screens (BRIEF roles lead, child-safety reviewer and language reviewer).
 *
 * <p>This code base has exactly two roles (USER, ADMIN; docs/security/RBAC.md) and the chain already requires ADMIN on
 * {@code /api/v1/admin/**}. The brief's three extra roles are NAMED ALLOW-LISTS on top of ADMIN, the same idea as
 * {@link ak.dev.nibras.app.appupdate.ReleaseAdmins}: {@code app.moderation.text.leads}, {@code app.moderation.text.child-safety-reviewers} and
 * {@code app.moderation.text.reviewers.<lang>} (see {@link TextModProperties}). An EMPTY list means every ADMIN. A listed name that is not an
 * ADMIN gets nothing, and neither does anybody who is not signed in. The check asks for the ADMIN authority itself, so a method that forgets
 * the chain's rule is still closed to ordinary members.</p>
 *
 * <p>A name in a list is a username, an email or a user id, compared in lower case. Use from {@code @PreAuthorize}:
 * {@code hasRole('ADMIN') and @textModRoles.lead(authentication)}.</p>
 */
@Component("textModRoles")
public class TextModRoles {

    private static final String ADMIN_AUTHORITY = "ROLE_" + Role.ADMIN.name();
    /** The reviewers map key that means every language. */
    public static final String ANY_LANGUAGE = "*";

    private final TextModProperties props;

    public TextModRoles(TextModProperties props) {
        this.props = props;
    }

    /** May change the roll-out, thresholds, word list approval and stop everything. */
    public boolean lead(Authentication auth) {
        return admin(auth) && listed(auth, props.getLeads());
    }

    /** May see priority-1 (child safety) reviews and set or lift a legal hold. A lead is not automatically one. */
    public boolean childSafety(Authentication auth) {
        return admin(auth) && listed(auth, props.getChildSafetyReviewers());
    }

    /** May resolve reviews and appeals in any language (a lead may, a reviewer listed for any language may). */
    public boolean anyReviewer(Authentication auth) {
        return reviewer(auth, null);
    }

    /**
     * May resolve a review or an appeal in {@code lang} ({@code null} = any language). Leads always may. With no reviewers configured at all,
     * every ADMIN may. With reviewers configured, a name must appear under {@code lang} or under {@code *}.
     */
    public boolean reviewer(Authentication auth, String lang) {
        if (!admin(auth)) return false;
        Map<String, List<String>> map = props.getReviewers();
        boolean anyConfigured = map != null && map.values().stream().anyMatch(l -> l != null && l.stream().anyMatch(s -> s != null && !s.isBlank()));
        if (!anyConfigured) return true;
        if (!names(props.getLeads()).isEmpty() && listed(auth, props.getLeads())) return true;   // a named lead may always
        Set<String> me = identities(auth);
        String key = lang == null ? null : lang.toLowerCase(Locale.ROOT);
        for (Map.Entry<String, List<String>> en : map.entrySet()) {
            String k = en.getKey() == null ? "" : en.getKey().toLowerCase(Locale.ROOT);
            boolean language = key == null || k.equals(key) || k.equals(ANY_LANGUAGE);
            if (language && intersects(names(en.getValue()), me)) return true;
        }
        return false;
    }

    /** True when any list restricts anything: used by the status page to say who is in charge. */
    public boolean restricted() {
        return !names(props.getLeads()).isEmpty() || !names(props.getChildSafetyReviewers()).isEmpty()
                || (props.getReviewers() != null && props.getReviewers().values().stream().anyMatch(l -> !names(l).isEmpty()));
    }

    // ── internals ──

    private static boolean admin(Authentication auth) {
        if (auth == null || !auth.isAuthenticated()) return false;
        for (GrantedAuthority a : auth.getAuthorities()) if (ADMIN_AUTHORITY.equals(a.getAuthority())) return true;
        return false;
    }

    /** An empty list means every ADMIN; otherwise the signed-in person must be named. */
    private static boolean listed(Authentication auth, List<String> list) {
        Set<String> names = names(list);
        if (names.isEmpty()) return true;
        return intersects(names, identities(auth));
    }

    private static boolean intersects(Set<String> names, Set<String> me) {
        for (String m : me) if (names.contains(m)) return true;
        return false;
    }

    private static Set<String> names(List<String> list) {
        if (list == null) return Set.of();
        return list.stream().filter(s -> s != null).flatMap(s -> java.util.Arrays.stream(s.split(","))).map(s -> s.trim().toLowerCase(Locale.ROOT)).filter(s -> !s.isEmpty()).collect(Collectors.toUnmodifiableSet());
    }

    private static Set<String> identities(Authentication auth) {
        Set<String> out = new java.util.HashSet<>();
        if (auth.getName() != null) out.add(auth.getName().toLowerCase(Locale.ROOT));
        if (auth.getPrincipal() instanceof User u) {
            if (u.getUsername() != null) out.add(u.getUsername().toLowerCase(Locale.ROOT));
            if (u.getEmail() != null) out.add(u.getEmail().toLowerCase(Locale.ROOT));
            if (u.getId() != null) out.add(u.getId().toString().toLowerCase(Locale.ROOT));
        }
        return out;
    }
}
