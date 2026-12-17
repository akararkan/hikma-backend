package ak.dev.nibras.app.research.entity;

import ak.dev.nibras.app.common.jdbc.BeforeInsert;
import org.springframework.data.relational.core.mapping.Column;
import org.springframework.data.annotation.Id;
import org.springframework.data.relational.core.mapping.InsertOnlyProperty;
import org.springframework.data.relational.core.mapping.Table;
import lombok.*;

import java.io.Serializable;
import java.time.LocalDateTime;
import java.util.UUID;

/**
 * Persistent view ledger for research papers — one row per (research, user)
 * pair, ever. Mirrors {@code PostView}. Replaces the previous Redis
 * 1h-window dedup so each authenticated user counts as a single view forever.
 */
@Table("research_views")
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class ResearchView {

    @Id
    private ResearchViewId id;

    @Column("first_viewed_at")
    @InsertOnlyProperty
    private LocalDateTime firstViewedAt;

    @BeforeInsert
    void onCreate() {
        if (firstViewedAt == null) firstViewedAt = LocalDateTime.now();
    }

    @Getter
    @Setter
    @NoArgsConstructor
    @AllArgsConstructor
    @EqualsAndHashCode
    public static class ResearchViewId implements Serializable {
        @Column("research_id")
        private UUID researchId;
        @Column("user_id")
        private UUID userId;
    }
}
