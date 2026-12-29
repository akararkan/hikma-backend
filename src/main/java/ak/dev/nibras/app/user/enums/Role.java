package ak.dev.nibras.app.user.enums;

import com.fasterxml.jackson.annotation.JsonCreator;

import java.util.Locale;

/**
 * The complete authorisation surface of the platform: exactly two roles.
 *
 * <ul>
 *   <li>{@link #USER}  — every member. Any USER may publish anything (posts, reels, stories, research,
 *       questions, answers, sounds ...) and edits only what they authored.</li>
 *   <li>{@link #ADMIN} — platform operator. Manages accounts (sanctions, roles, disable) and
 *       <em>moderates</em> content (hold, take down, restore, decide appeals). An ADMIN never edits,
 *       rewrites or re-owns another person's publication — see
 *       {@link ak.dev.nibras.app.common.security.ContentAccessPolicy} and docs/security/RBAC.md.
 *       The ONLY role that can grant roles.</li>
 * </ul>
 *
 * <p>History: the platform used to have RESEARCHER, SCHOLAR, MODERATOR, SUPPORT and ANALYST tiers.
 * They were removed by migration {@code 028-rbac-admin-user}. Old rows, tokens and messages that still
 * carry one of those names are read tolerantly as {@link #USER} ({@link #fromLegacy(String)}) — least
 * privilege, never an automatic promotion.</p>
 */
public enum Role {
    USER,
    ADMIN;

    /**
     * Lenient parse for anything read from storage, tokens or events: {@code ADMIN} (any case) is ADMIN;
     * everything else — including the retired tier names and garbage — is USER.
     */
    @JsonCreator
    public static Role fromLegacy(String raw) {
        if (raw == null) return USER;
        String v = raw.trim().toUpperCase(Locale.ROOT);
        if (v.startsWith("ROLE_")) v = v.substring(5);
        return "ADMIN".equals(v) ? ADMIN : USER;
    }

    /** Strict parse for admin input: only {@code USER} or {@code ADMIN} are accepted. */
    public static Role parseStrict(String raw) {
        if (raw == null) throw new IllegalArgumentException("role is required");
        String v = raw.trim().toUpperCase(Locale.ROOT);
        return switch (v) {
            case "USER" -> USER;
            case "ADMIN" -> ADMIN;
            default -> throw new IllegalArgumentException("role must be USER or ADMIN");
        };
    }
}
