package ak.dev.nibras.app.research.entity;

import ak.dev.nibras.app.common.jdbc.BeforeUpdate;
import ak.dev.nibras.app.common.jdbc.BeforeInsert;
import org.springframework.data.annotation.Transient;
import ak.dev.nibras.app.common.jdbc.AutoId;
import org.springframework.data.relational.core.mapping.Column;
import org.springframework.data.annotation.Id;
import org.springframework.data.relational.core.mapping.Table;
import ak.dev.nibras.app.common.BaseAuditEntity;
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
public class ResearchContributor extends BaseAuditEntity implements ak.dev.nibras.app.common.jdbc.hydration.LazyOwner<ResearchContributor> {

    @Id
    @AutoId
    @Column("id")
    private UUID id;

    @Column("research_id")
    private UUID researchId;

    @Column("user_id")
    @Getter(AccessLevel.NONE)
    private UUID userId;

    /** The contributing user. Not a column — read on first use (see {@code ResearchContributorHydrator}). */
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

    // ── Relations: read on first use, for the whole result set at once ─────
    //    (see ak.dev.nibras.app.common.jdbc.hydration.LazyRelations)

    public static final int REL_USER = 1;

    @Transient
    @Getter(AccessLevel.NONE)
    @Setter(AccessLevel.NONE)
    private transient ak.dev.nibras.app.common.jdbc.hydration.LazyRelations<ResearchContributor> lazy;

    @Override
    public void lazy(ak.dev.nibras.app.common.jdbc.hydration.LazyRelations<ResearchContributor> relations) {
        this.lazy = relations;
        this.user = null;
    }

    @Override
    public ak.dev.nibras.app.common.jdbc.hydration.LazyRelations<ResearchContributor> lazy() {
        return lazy;
    }

    public User getUser() {
        if (user == null && userId != null && lazy != null) lazy.load(REL_USER);
        return user;
    }

    public void fillUser(User value) {
        if (user == null) user = value;
    }
}
