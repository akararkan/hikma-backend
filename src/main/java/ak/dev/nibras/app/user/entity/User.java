package ak.dev.nibras.app.user.entity;

import org.springframework.data.annotation.Transient;
import ak.dev.nibras.app.common.jdbc.AutoId;
import org.springframework.data.relational.core.mapping.Column;
import org.springframework.data.annotation.Id;
import org.springframework.data.relational.core.mapping.Table;
import ak.dev.nibras.app.common.AuditedAggregate;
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
 * dimension — {@code USER}, {@code SCHOLAR}, {@code RESEARCHER}, {@code ADMIN}.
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
// Batch-init User proxies (feed authors, comment users, notification actors):
// a page of rows resolves its lazy to-one User references in one IN query.
public class User extends AuditedAggregate implements UserDetails {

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
    private Role role = Role.SCHOLAR;

    /** ORCID researcher identifier, e.g. 0000-0002-1825-0097. */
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
    // columnDefinition carries the DEFAULT so Hibernate's auto-DDL can ADD the
    // column on an existing table — without a DEFAULT, ALTER TABLE ADD COLUMN
    // … NOT NULL fails on any row already in the table.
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
     * The public profile row, loaded with the user by {@code UserHydrator} — the
     * row only: its links, contacts, attachments and specializations come with a
     * profile read through {@code UserProfileRepository}.
     */
    @Transient
    private UserProfile profile;

    // ── UserDetails ───────────────────────────────────────────────────────────

    @Override
    public Collection<? extends GrantedAuthority> getAuthorities() {
        // SCHOLAR carries RESEARCHER privileges (a scholar IS a researcher);
        // every other role just maps to its own authority.
        if (role == Role.SCHOLAR) {
            return List.of(
                new SimpleGrantedAuthority("ROLE_SCHOLAR"),
                new SimpleGrantedAuthority("ROLE_RESEARCHER")
            );
        }
        return List.of(new SimpleGrantedAuthority("ROLE_" + role.name()));
    }

    @Override
 public String getPassword()              { return password; }
    // getUsername() is provided by Lombok's @Getter — returns the username field.
    @Override
 public boolean isAccountNonExpired()     { return isAccountNonExpired; }
    @Override
 public boolean isAccountNonLocked()      { return isAccountNonLocked; }
    @Override
 public boolean isCredentialsNonExpired() { return isCredentialsNonExpired; }

    @Override
 public boolean isEnabled()               { return isEnabled && deletedAt == null; }

    // ── Helpers ───────────────────────────────────────────────────────────────

    public String  getFullName()       { return fname + " " + lname; }
    public boolean isDeleted()         { return deletedAt != null; }
    public boolean isEmailVerified()   { return emailVerifiedAt != null; }

    /** Convenience: a scholar account (the role implies verification). */
    public boolean isVerifiedScholar() {
        return role == Role.SCHOLAR;
    }

    /** Convenience: any account allowed to publish research (scholars + researchers). */
    public boolean isResearcher() {
        return role == Role.SCHOLAR || role == Role.RESEARCHER;
    }

    // ── Profile convenience accessors (delegate to UserProfile) ──────────────
    // Used widely across post/qna/research/search modules without touching
    // each call site individually.

    public String  getProfileImage()  { return profile != null ? profile.getAvatarUrl()       : null; }
    public String  getLocation()      { return profile != null ? profile.getLocation()          : null; }
    public String  getProfileBio()    { return profile != null ? profile.getProfileBio()        : null; }
    public String  getSelfDescriber() { return profile != null ? profile.getSelfDescriber()     : null; }
    public boolean isProfileLocked()  { return profile != null && profile.isProfileLocked(); }
}
