package ak.dev.nibras.app.user.dto.response;

import ak.dev.nibras.app.user.enums.Role;

import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

/**
 * A member as the API shows them. {@code email}, {@code role} and {@code isEmailVerified} are PRIVATE: they are filled
 * only for the account holder and for ADMIN (see {@code UserMapper#toResponse(User, ProfileViewer)}) and are null, hence
 * absent from the JSON (non_null inclusion), for everyone else including anonymous callers. The field names are unchanged.
 */
public record UserResponse(
    UUID            id,
    String          fname,
    String          lname,
    String          username,
    /** PRIVATE: self and ADMIN only; null for everyone else. */
    String          email,
    /** PRIVATE: self and ADMIN only; null for everyone else. */
    Role            role,
    List<BadgeDto>  badges,
    /** Server-side verified flag (approved verification) — the only source clients should use for the check mark. */
    boolean         verified,
    /** PRIVATE: self and ADMIN only; null for everyone else. */
    Boolean         isEmailVerified,
    ProfileResponse profile,
    LocalDateTime   createdAt,
    /**
     * ACTIVE, SUSPENDED or DEACTIVATED for everyone; on the member's own
     * account also RESTRICTED (may not publish for now) and UNVERIFIED.
     */
    String          status
) {

    /** The same member with every private field dropped (what any stranger gets). */
    public UserResponse withoutPrivateFields() {
        if (email == null && role == null && isEmailVerified == null) return this;
        return new UserResponse(id, fname, lname, username, null, null, badges, verified, null, profile, createdAt, status);
    }

    /**
     * What a viewer who may not see a PRIVATE account's content gets: the locked-profile header the app already shows
     * (name, handle, avatar, bio, counts; docs/privacy/PRIVATE_ACCOUNTS.md §2) and nothing else.
     */
    public UserResponse asPrivateCard() {
        UserResponse safe = withoutPrivateFields();
        return new UserResponse(safe.id, safe.fname, safe.lname, safe.username, null, null, safe.badges, safe.verified, null,
                safe.profile == null ? null : safe.profile.asPrivateCard(), safe.createdAt, safe.status);
    }
}
