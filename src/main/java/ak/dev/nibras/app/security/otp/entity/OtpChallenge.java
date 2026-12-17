package ak.dev.nibras.app.security.otp.entity;

import ak.dev.nibras.app.common.jdbc.AutoId;
import ak.dev.nibras.app.common.jdbc.BeforeInsert;
import org.springframework.data.relational.core.mapping.Column;
import org.springframework.data.annotation.Id;
import org.springframework.data.relational.core.mapping.InsertOnlyProperty;
import org.springframework.data.relational.core.mapping.Table;
import ak.dev.nibras.app.security.otp.enums.OtpPurpose;
import lombok.*;

import java.time.LocalDateTime;
import java.util.UUID;

/**
 * Audit record of an OTP challenge (spec §2.4). Redis holds the live code with a
 * TTL (the fast path + free expiry); this Postgres row is the durable audit
 * trail — who requested a code, when, from where, and how many attempts.
 *
 * <p>The plaintext code is NEVER stored — only {@code codeHash =
 * HMAC-SHA256(code, pepper)}. The {@code destinationHash} likewise hides the
 * raw phone number.</p>
 */
@Table("otp_challenges")
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class OtpChallenge {

    @Id
    @AutoId
    @Column("id")
    private UUID id;

    /** {@code HMAC-SHA256(E164, pepper)} — never the raw destination. */
    @Column("destination_hash")
    private String destinationHash;

    /** {@code HMAC-SHA256(code, pepper)}. */
    @Column("code_hash")
    private String codeHash;

    @Column("purpose")
    private OtpPurpose purpose;

    @Column("attempts")
    @Builder.Default
    private int attempts = 0;

    @Column("expires_at")
    private LocalDateTime expiresAt;

    @Column("consumed_at")
    private LocalDateTime consumedAt;

    @Column("ip")
    private String ip;

    @Column("device_id")
    private String deviceId;

    @Column("created_at")
    @InsertOnlyProperty
    private LocalDateTime createdAt;

    @BeforeInsert
    void onCreate() {
        if (createdAt == null) createdAt = LocalDateTime.now();
    }

    public boolean isConsumed() { return consumedAt != null; }
    public boolean isExpired()  { return LocalDateTime.now().isAfter(expiresAt); }
}
