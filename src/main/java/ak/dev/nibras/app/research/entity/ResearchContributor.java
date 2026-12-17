package ak.dev.nibras.app.research.entity;

import ak.dev.nibras.app.common.jdbc.BeforeUpdate;
import ak.dev.nibras.app.common.jdbc.BeforeInsert;
import org.springframework.data.annotation.Transient;
import ak.dev.nibras.app.common.jdbc.AutoId;
import org.springframework.data.relational.core.mapping.Column;
import org.springframework.data.annotation.Id;
import org.springframework.data.relational.core.mapping.Table;
import ak.dev.nibras.app.common.AuditedAggregate;
import ak.dev.nibras.app.research.enums.ContributorRole;
import ak.dev.nibras.app.user.entity.User;
import lombok.*;

import java.util.UUID;

/**
 * A named participant on a research publication other than the corresponding
 * (owning) researcher.
 *
 * <p>Each row links a {@link Research} to a {@link User} with a
 * {@link ContributorRole}. Only the owning researcher may add or remove
 * contributors; the contributor list is unique on
 * {@code (research_id, user_id)}.</p>
 */
@Table("research_contributors")
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class ResearchContributor extends AuditedAggregate {

    @Id
    @AutoId
    @Column("id")
    private UUID id;

    @Column("research_id")
    private UUID researchId;

    @Column("user_id")
    @Getter(AccessLevel.NONE)
    private UUID userId;

    /** The contributing user. Not a column — loaded with the row by {@code ResearchContributorHydrator}. */
    @Transient
    private User user;

    public UUID getUserId() {
        return user != null ? user.getId() : userId;
    }

    @BeforeInsert
    @BeforeUpdate
    void syncForeignKeys() {
        if (user != null) userId = user.getId();
    }

    @Column("role")
    @Builder.Default
    private ContributorRole role = ContributorRole.CO_AUTHOR;

    /** Position in the author/contributor list — lower = listed earlier. */
    @Column("display_order")
    @Builder.Default
    private Integer displayOrder = 0;

    /** Optional free-text describing the specific contribution. */
    @Column("contribution_note")
    private String contributionNote;
}
