package ak.dev.nibras.app.chat.entity;

import ak.dev.nibras.app.common.jdbc.AutoId;
import org.springframework.data.relational.core.mapping.Column;
import org.springframework.data.annotation.Id;
import org.springframework.data.relational.core.mapping.Table;
import ak.dev.nibras.app.common.AuditedAggregate;
import lombok.*;

import java.time.LocalDateTime;
import java.util.UUID;

/**
 * A Telegram-style group invite link. Only a SHA-256 hash of the opaque token is
 * stored — the plaintext token is shown once at creation and never persisted, so
 * a database leak can't reconstruct working links (the token itself is 64 hex
 * chars of UUID entropy, so an unsalted digest is not brute-forceable). Revoking rotates the token by
 * marking this row revoked and (optionally) issuing a new one.
 */
@Table("conversation_invites")
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class ConversationInvite extends AuditedAggregate {

    @Id
    @AutoId
    @Column("id")
    private UUID id;

    @Column("conversation_id")
    private UUID conversationId;

    /** SHA-256 hash of the opaque token. */
    @Column("token_hash")
    private String tokenHash;

    @Column("created_by_user")
    private UUID createdByUser;

    /** Null = never expires. */
    @Column("expires_at")
    private LocalDateTime expiresAt;

    /** Null = unlimited uses. */
    @Column("max_uses")
    private Integer maxUses;

    @Column("use_count")
    @Builder.Default
    private int useCount = 0;

    @Column("revoked")
    @Builder.Default
    private boolean revoked = false;

    public boolean isUsable() {
        if (revoked) return false;
        if (expiresAt != null && expiresAt.isBefore(LocalDateTime.now())) return false;
        if (maxUses != null && useCount >= maxUses) return false;
        return true;
    }
}
