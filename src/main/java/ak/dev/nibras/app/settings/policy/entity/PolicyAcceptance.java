package ak.dev.nibras.app.settings.policy.entity;

import ak.dev.nibras.app.common.jdbc.BeforeInsert;
import ak.dev.nibras.app.common.jdbc.BeforeUpdate;
import org.springframework.data.relational.core.mapping.Column;
import org.springframework.data.annotation.Id;
import org.springframework.data.relational.core.mapping.Table;
import lombok.*;

import java.io.Serializable;
import java.time.LocalDateTime;
import java.util.UUID;

/**
 * Records that a user accepted a given policy document at a given version
 * (spec §19), so a re-consent prompt can be triggered when a policy changes
 * materially. Composite key {@code (userId, policyKey)} — one current
 * acceptance per policy, upserted on re-accept.
 */
@Table("policy_acceptances")
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class PolicyAcceptance {

    @Id
    private PolicyAcceptanceId id;

    @Column("version")
    private String version;

    @Column("accepted_at")
    private LocalDateTime acceptedAt;

    @BeforeInsert
    @BeforeUpdate
    void touch() {
        if (acceptedAt == null) acceptedAt = LocalDateTime.now();
    }

    @Getter
    @Setter
    @NoArgsConstructor
    @AllArgsConstructor
    @Builder
    @EqualsAndHashCode
    public static class PolicyAcceptanceId implements Serializable {
        @Column("user_id")
        private UUID userId;
        @Column("policy_key")
        private String policyKey;
    }
}
