package ak.dev.nibras.app.qna.entity;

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
 * Persistent view ledger for questions — one row per (question, user) pair,
 * ever. Mirrors {@code PostView} / {@code ResearchView}. Replaces the previous
 * Redis 1h-window dedup so each authenticated user counts as a single view
 * forever.
 */
@Table("question_views")
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class QuestionView {

    @Id
    private QuestionViewId id;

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
    public static class QuestionViewId implements Serializable {
        @Column("question_id")
        private UUID questionId;
        @Column("user_id")
        private UUID userId;
    }
}
