package ak.dev.nibras.app.settings.data.entity;

import org.springframework.data.relational.core.mapping.Column;
import org.springframework.data.annotation.Id;
import org.springframework.data.relational.core.mapping.Table;
import lombok.*;

import java.time.LocalDateTime;
import java.util.UUID;

/**
 * Tombstone retained after a purge (spec §16, "What is intentionally retained").
 * The id equals the old user id and prevents id reuse; nothing else is kept.
 */
@Table("deleted_accounts")
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class DeletedAccount {

    /** The old user id — NOT generated. */
    @Id
    @Column("id")
    private UUID id;

    @Column("deleted_at")
    private LocalDateTime deletedAt;
}
