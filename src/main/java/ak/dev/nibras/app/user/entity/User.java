package ak.dev.nibras.app.user.entity;

import org.springframework.data.annotation.Transient;
import ak.dev.nibras.app.common.jdbc.AutoId;
import org.springframework.data.relational.core.mapping.Column;
import org.springframework.data.annotation.Id;
import org.springframework.data.relational.core.mapping.Table;
import ak.dev.nibras.app.common.BaseAuditEntity;
import ak.dev.nibras.app.common.enums.Language;
import ak.dev.nibras.app.user.enums.Role;
import lombok.*;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.userdetails.UserDetails;

import java.time.LocalDateTime;
import java.util.*;

/**
 * Auth-side user. Public/social fields live on {@link UserProfile} (1:1).
 *
 * <p>Authorisation surface is intentionally tiny: {@link Role} is the only
 * dimension — {@code USER} or {@code ADMIN}.
 * No separate account-type or verification-tier complexity; the badge a user
 * displays follows directly from their role (see
 * {@code UserMapper.resolveBadges}).</p>
 *
 * <h3>Spring Security note</h3>
 * <p>We do <strong>not</strong> override {@link UserDetails#getUsername()} —
 * Lombok's generated getter on the {@code username} field satisfies the
 * interface and returns the actual handle. The auth flow looks up users by
 * email-or-username via {@code CustomUserDetailsService.loadUserByUsername},
 * which accepts either form, so the principal name is irrelevant to login.
 * This used to be overridden to return {@code email}, which silently broke
 * every business call site that asked for a user's display handle.</p>
 */
@Table("users")
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class User extends BaseAuditEntity implements UserDetails, ak.dev.nibras.app.common.jdbc.hydration.LazyOwner<User> {

    @Id
    @AutoId
    @Column("id")
    private UUID id;

    // ── Identity ──────────────────────────────────────────────────────────────

    @Column("fname")
    private String fname;

    @Column("lname")
    private String lname;

    /** User-chosen handle, e.g. {@code mala}. Never derived from email. */
    @Column("username")
    private String username;

    @Column("email")
    private String email;

    @Column("password")
    private String password;

    // ── Phone (spec §2 — phone registration / OTP; additive, populated only
    //    once a user verifies a phone number) ──────────────────────────────────

    /** Normalised E.164 phone, e.g. {@code +9647501234567}. Nullable until verified. */
    @Column("phone_e164")
    private String phoneE164;

    /**
     * Keyed hash of the E.164 phone ({@code HMAC-SHA256(e164, SERVER_PEPPER)}) —
     * lets contact-sync match on phone without ever storing the raw number in a
     * form a DB dump could reverse. Indexed for the matching join.
     */
    @Column("phone_hmac")
    private String phoneHmac;

    @Column("phone_verified_at")
    private LocalDateTime phoneVerifiedAt;

    // ── Authorization ─────────────────────────────────────────────────────────

    @Column("role")
    @Builder.Default
    private Role role = Role.USER;

    /** Optional ORCID identifier (profile detail only — it grants no privilege). */
    @Column("orcid_id")
    private String orcidId;

    /** User's preferred UI and email language. */
    @Column("preferred_language")
    @Builder.Default
    private Language preferredLanguage = Language.EN;

    // ── Spring Security flags ─────────────────────────────────────────────────

    @Column("is_enabled")
    @Builder.Default
    private boolean isEnabled = false;

    @Column("is_account_non_expired")
    @Builder.Default
    private boolean isAccountNonExpired = true;

    @Column("is_account_non_locked")
    @Builder.Default
    private boolean isAccountNonLocked = true;

    @Column("is_credentials_non_expired")
    @Builder.Default
    private boolean isCredentialsNonExpired = true;

    // ── Sanctions (derived from user_sanctions by SanctionService) ─────────────
    // Insert-only: written by one targeted UPDATE when a sanction is issued or
    // lifted, never by a full-row save of the user, so a stale copy of this
    // object can never undo a sanction.

    /** Until when the account is suspended (a ban: year 9999). {@code null} = not suspended. */
    @Column("suspended_until")
    @org.springframework.data.relational.core.mapping.InsertOnlyProperty
    private LocalDateTime suspendedUntil;

    /** Until when the member may not publish anything. {@code null} = no restriction. */
    @Column("posting_restricted_until")
    @org.springframework.data.relational.core.mapping.InsertOnlyProperty
    private LocalDateTime postingRestrictedUntil;

    // ── Verification ──────────────────────────────────────────────────────────

    @Column("email_verified_at")
    private LocalDateTime emailVerifiedAt;

    @Column("two_factor_enabled")
    @Builder.Default
    private boolean twoFactorEnabled = false;

    /** AES-GCM-encrypted TOTP secret (spec §12). Decryptable to verify codes. */
    @Column("two_factor_secret")
    private String twoFactorSecret;

    /**
     * Last accepted TOTP step index (spec §12 replay guard). A code cannot be
     * used twice: verification requires the presented step to be strictly
     * greater than this value.
     */
    @Column("two_factor_last_step")
    private Long twoFactorLastStep;

    /**
     * IANA timezone for Do-Not-Disturb evaluation (spec §8), e.g.
     * {@code Asia/Baghdad}. Stored as a zone id, never a UTC offset — offsets
     * break on DST changes. Nullable → DND evaluation falls back to UTC.
     */
    @Column("timezone")
    private String timezone;

    // ── Email notification preferences ────────────────────────────────────────

    @Column("email_notifications_enabled")
    @Builder.Default
    private boolean emailNotificationsEnabled = true;

    @Column("email_social_enabled")
    @Builder.Default
    private boolean emailSocialEnabled = true;

    @Column("email_mentions_enabled")
    @Builder.Default
    private boolean emailMentionsEnabled = true;

    @Column("email_system_enabled")
    @Builder.Default
    private boolean emailSystemEnabled = true;

    /**
     * Opt-out for the daily {@code TRENDING_DIGEST} notification (X-style
     * "what scholars and researchers are talking about today"). Separate from
     * {@code emailSystemEnabled} so a user can keep account-warning emails
     * while muting the digest. Default {@code true}.
     */
    @Column("email_trending_enabled")
    @Builder.Default
    private boolean emailTrendingEnabled = true;

    // ── Session ───────────────────────────────────────────────────────────────

    @Column("last_login_at")
    private LocalDateTime lastLoginAt;

    @Column("deleted_at")
    private LocalDateTime deletedAt;

    // ── Relations (not columns) ────────────────────────────────────────────────

    /**
     * The public profile. Not a column: read on first use — and then for every
     * user of the same result set at once (see {@code UserHydrator}). A request
     * that only needs the user row never reads it.
     */
    @Transient
    @Setter(AccessLevel.NONE)
    private UserProfile profile;

    public static final int REL_PROFILE = 1;

    @Transient
    @Getter(AccessLevel.NONE)
    @Setter(AccessLevel.NONE)
    private transient ak.dev.nibras.app.common.jdbc.hydration.LazyRelations<User> lazy;

    @Override
    public void lazy(ak.dev.nibras.app.common.jdbc.hydration.LazyRelations<User> relations) {
        this.lazy = relations;
        this.profile = null;
    }

    @Override
    public ak.dev.nibras.app.common.jdbc.hydration.LazyRelations<User> lazy() {
        return lazy;
    }

    public UserProfile getProfile() {
        if (profile == null && lazy != null) lazy.load(REL_PROFILE);
        return profile;
    }

    /** Assigning a profile (or none) settles the relation: nothing is read afterwards. */
    public void setProfile(UserProfile profile) {
        this.profile = profile;
        this.lazy = null;
    }

    public void fillProfile(UserProfile value) {
        if (profile == null) profile = value;
    }

    // ── UserDetails ───────────────────────────────────────────────────────────

    @Override
    public Collection<? extends GrantedAuthority> getAuthorities() {
        // Exactly one authority per role: ROLE_USER or ROLE_ADMIN. ADMIN deliberately does NOT inherit any
        // content-editing power — publishing/editing is decided per piece of content by ContentAccessPolicy.
        return List.of(new SimpleGrantedAuthority("ROLE_" + (role == null ? Role.USER : role).name()));
    }

    @Override
 public String getPassword()              { return password; }
    // getUsername() is provided by Lombok's @Getter — returns the username field.
    @Override
 public boolean isAccountNonExpired()     { return isAccountNonExpired; }
    @Override
 public boolean isAccountNonLocked()      { return isAccountNonLocked && !isSuspended(); }

    /** Suspended or banned right now. Spring Security then treats the account as locked. */
    public boolean isSuspended() {
        return suspendedUntil != null && suspendedUntil.isAfter(LocalDateTime.now());
    }

    /** May not publish right now (a suspended account cannot do anything anyway). */
    public boolean isPostingRestricted() {
        return isSuspended()
                || (postingRestrictedUntil != null && postingRestrictedUntil.isAfter(LocalDateTime.now()));
    }
    @Override
 public boolean isCredentialsNonExpired() { return isCredentialsNonExpired; }

    @Override
 public boolean isEnabled()               { return isEnabled && deletedAt == null; }

    // ── Helpers ───────────────────────────────────────────────────────────────

    public String  getFullName()       { return fname + " " + lname; }
    public boolean isDeleted()         { return deletedAt != null; }
    public boolean isEmailVerified()   { return emailVerifiedAt != null; }

    // ── Profile convenience accessors (delegate to UserProfile) ──────────────
    // Used widely across post/qna/research/search modules without touching
    // each call site individually.

    public String  getProfileImage()  { UserProfile p = getProfile(); return p != null ? p.getAvatarUrl() : null; }
    public String  getLocation()  { UserProfile p = getProfile(); return p != null ? p.getLocation() : null; }
    public String  getProfileBio()  { UserProfile p = getProfile(); return p != null ? p.getProfileBio() : null; }
    public String  getSelfDescriber()  { UserProfile p = getProfile(); return p != null ? p.getSelfDescriber() : null; }
    public boolean isProfileLocked()  { UserProfile p = getProfile(); return p != null && p.isProfileLocked(); }
}
