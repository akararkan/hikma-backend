package ak.dev.nibras.app.user.entity;

import ak.dev.nibras.app.common.jdbc.AutoId;
import ak.dev.nibras.app.common.jdbc.BeforeInsert;
import org.springframework.data.relational.core.mapping.Column;
import org.springframework.data.annotation.Id;
import org.springframework.data.relational.core.mapping.InsertOnlyProperty;
import org.springframework.data.relational.core.mapping.Table;
import ak.dev.nibras.app.user.enums.Role;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.LocalDateTime;
import java.util.UUID;

/**
 * Admin-issued onboarding invite (user-administration.md §3.4) — the platform
 * previously had no user-onboarding invite of any kind.
 * Consuming the opaque token creates the account pre-verified with the
 * invited role via the shared provisioning path.
 */
@Table("user_invites")
@Getter
@Setter
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class UserInvite {

    @Id
    @AutoId
    @Column("id")
    private UUID id;

    @Column("email")
    private String email;

    @Column("role")
    private Role role;

    /** Opaque URL-safe token — single active use. */
    @Column("token")
    private String token;

    @Column("invited_by")
    private UUID invitedBy;

    @Column("expires_at")
    private LocalDateTime expiresAt;

    @Column("used_at")
    private LocalDateTime usedAt;

    @Column("revoked_at")
    private LocalDateTime revokedAt;

    @Column("created_at")
    @InsertOnlyProperty
    private LocalDateTime createdAt;

    @BeforeInsert
    void onCreate() {
        if (createdAt == null) createdAt = LocalDateTime.now();
        if (expiresAt == null) expiresAt = createdAt.plusDays(7);
    }

    public boolean isUsable() {
        return usedAt == null && revokedAt == null && expiresAt.isAfter(LocalDateTime.now());
    }
}
