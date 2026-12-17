package ak.dev.nibras.app.moderation.entity;

import ak.dev.nibras.app.common.jdbc.AutoId;
import ak.dev.nibras.app.common.jdbc.BeforeInsert;
import org.springframework.data.relational.core.mapping.Column;
import org.springframework.data.annotation.Id;
import org.springframework.data.relational.core.mapping.InsertOnlyProperty;
import org.springframework.data.relational.core.mapping.Table;
import ak.dev.nibras.app.moderation.enums.ModerationLabel;
import ak.dev.nibras.app.moderation.enums.TrainingExampleSource;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/**
 * One labeled {@code (text, 6 binary labels)} row — {@code training_examples} in
 * MODERATION_ROADMAP.md §9. This table is the dataset the training container
 * fine-tunes on, and it is the whole point of §13: every admin correction lands
 * here instead of evaporating into a support ticket.
 *
 * <p>Append-mostly. Rows are editable (to fix a bad label before it is trained
 * on) and deletable from the dataset browser (§12.3), but nothing in the
 * automated path ever rewrites them.</p>
 */
@Table("moderation_training_examples")
@Getter
@Setter
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class ModerationTrainingExample {

    @Id
    @AutoId
    @Column("id")
    private UUID id;

    @Column("text")
    private String text;

    /**
     * Normalized form of {@link #text}, unique-indexed to keep the dataset from
     * filling up with the same sentence promoted twice from two review rows.
     */
    @Column("text_hash")
    private String textHash;

    @Column("toxic")
    @Builder.Default
    private short toxic = 0;

    @Column("severe_toxic")
    @Builder.Default
    private short severeToxic = 0;

    @Column("obscene")
    @Builder.Default
    private short obscene = 0;

    @Column("threat")
    @Builder.Default
    private short threat = 0;

    @Column("insult")
    @Builder.Default
    private short insult = 0;

    @Column("identity_hate")
    @Builder.Default
    private short identityHate = 0;

    @Column("source")
    private TrainingExampleSource source;

    /** The moderation case this was promoted from, when it came out of the queue. */
    @Column("case_id")
    private UUID caseId;

    @Column("note")
    private String note;

    @Column("added_by")
    private UUID addedBy;

    @Column("added_at")
    @InsertOnlyProperty
    private LocalDateTime addedAt;

    /** Set once this row has been included in a completed training run. */
    @Column("trained_in_version")
    private String trainedInVersion;

    @BeforeInsert
    void onCreate() {
        if (addedAt == null) addedAt = LocalDateTime.now();
    }

    /** Wire shape the training container expects: {@code {"toxic": 1, ...}}. */
    public Map<String, Integer> labelMap() {
        Map<String, Integer> labels = new LinkedHashMap<>();
        labels.put(ModerationLabel.TOXIC.wire(), (int) toxic);
        labels.put(ModerationLabel.SEVERE_TOXIC.wire(), (int) severeToxic);
        labels.put(ModerationLabel.OBSCENE.wire(), (int) obscene);
        labels.put(ModerationLabel.THREAT.wire(), (int) threat);
        labels.put(ModerationLabel.INSULT.wire(), (int) insult);
        labels.put(ModerationLabel.IDENTITY_HATE.wire(), (int) identityHate);
        return labels;
    }

    public void applyLabels(Map<String, ?> labels) {
        if (labels == null) return;
        toxic = flag(labels.get(ModerationLabel.TOXIC.wire()));
        severeToxic = flag(labels.get(ModerationLabel.SEVERE_TOXIC.wire()));
        obscene = flag(labels.get(ModerationLabel.OBSCENE.wire()));
        threat = flag(labels.get(ModerationLabel.THREAT.wire()));
        insult = flag(labels.get(ModerationLabel.INSULT.wire()));
        identityHate = flag(labels.get(ModerationLabel.IDENTITY_HATE.wire()));
    }

    /** True when no label is set — a clean/negative example, which the dataset needs too. */
    public boolean clean() {
        return (toxic | severeToxic | obscene | threat | insult | identityHate) == 0;
    }

    private static short flag(Object value) {
        if (value == null) return 0;
        if (value instanceof Boolean b) return (short) (b ? 1 : 0);
        if (value instanceof Number n) return (short) (n.intValue() > 0 ? 1 : 0);
        return (short) ("1".equals(value.toString()) || "true".equalsIgnoreCase(value.toString()) ? 1 : 0);
    }
}
