package ak.dev.nibras.app.security.twofa.entity;

import ak.dev.nibras.app.common.jdbc.AutoId;
import ak.dev.nibras.app.common.jdbc.BeforeInsert;
import org.springframework.data.relational.core.mapping.Column;
import org.springframework.data.annotation.Id;
import org.springframework.data.relational.core.mapping.InsertOnlyProperty;
import org.springframework.data.relational.core.mapping.Table;
import lombok.*;

import java.time.LocalDateTime;
import java.util.UUID;

/**
 * A single-use 2FA recovery code (spec §12). 10 are generated at once, displayed
 * once, and stored only as a hash. Consumed atomically; regenerating a set
 * invalidates the entire previous set.
 */
@Table("recovery_codes")
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class RecoveryCode {

    @Id
    @AutoId
    @Column("id")
    private UUID id;

    @Column("user_id")
    private UUID userId;

    /** Hash of the code (spec wants Argon2id; this offline build hashes with the
     *  platform's configured PasswordEncoder — BCrypt — see RecoveryCodeService). */
    @Column("code_hash")
    private String codeHash;

    @Column("used_at")
    private LocalDateTime usedAt;

    @Column("created_at")
    @InsertOnlyProperty
    private LocalDateTime createdAt;

    @BeforeInsert
    void onCreate() {
        if (createdAt == null) createdAt = LocalDateTime.now();
    }
}
