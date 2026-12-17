package ak.dev.nibras.app.moderation.entity;

import ak.dev.nibras.app.common.jdbc.AutoId;
import org.springframework.data.relational.core.mapping.Column;
import org.springframework.data.annotation.Id;
import org.springframework.data.annotation.Transient;
import org.springframework.data.relational.core.mapping.Table;
import ak.dev.nibras.app.moderation.enums.ModerationVerdict;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.util.UUID;

/**
 * One text field belonging to a {@link ModerationCase} —
 * {@code moderation_fields} in MODERATION_ROADMAP.md §9.
 *
 * <p>Fields are scored independently so the queue can say <em>which</em> field
 * tripped ("the third tag", not "the post"), while the entity-level verdict is
 * the worst of them (§5.4).</p>
 */
@Table("moderation_case_fields")
@Getter
@Setter
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class ModerationCaseField {

    @Id
    @AutoId
    @Column("id")
    private UUID id;

    /** Set when the field is stored (and by {@code ModerationCase.addField} once the case has an id). */
    @Column("case_id")
    private UUID moderationCaseId;

    /** {@code title}, {@code body}, {@code tag}, {@code alt_text}, {@code caption}, … */
    @Column("field_name")
    private String fieldName;

    /**
     * The submitted text, verbatim. Retained so a moderator can review what was
     * actually said even after the content row is gone; treated as user content
     * for retention/erasure purposes (§15).
     */
    @Column("text")
    private String text;

    @Column("verdict")
    private ModerationVerdict verdict;

    /** Raw per-label probabilities from the inference service, as JSON. */
    @Column("scores")
    private String scoresJson;

    @Column("max_label")
    private String maxLabel;

    @Column("max_score")
    @Builder.Default
    private Double maxScore = 0.0;

    @Column("blocklist_hit")
    private String blocklistHit;

    /** True once a decision was written to this (already stored) field and it still has to be saved. */
    @Transient
    private boolean dirty;
}
