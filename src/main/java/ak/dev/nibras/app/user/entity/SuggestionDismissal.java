package ak.dev.nibras.app.user.entity;

import org.springframework.data.relational.core.mapping.Column;
import org.springframework.data.annotation.Id;
import org.springframework.data.relational.core.mapping.Table;
import lombok.*;

import java.io.Serializable;
import java.time.Instant;
import java.util.UUID;

/**
 * "Don't show me this person" — the explicit negative-feedback signal for
 * friend suggestions. A dismissed candidate is removed immediately and
 * excluded from every future recompute (platforms treat ignored/hidden
 * suggestions as one of the strongest negative signals).
 */
@Table("suggestion_dismissals")
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class SuggestionDismissal {

    @Id
    private Key id;

    @Column("dismissed_at")
    private Instant dismissedAt;

    @Getter
    @Setter
    @NoArgsConstructor
    @AllArgsConstructor
    @EqualsAndHashCode
    public static class Key implements Serializable {
        @Column("user_id")
 private UUID userId;
        @Column("candidate_id")
 private UUID candidateId;
    }
}
