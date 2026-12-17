package ak.dev.nibras.app.moderation.entity;

import ak.dev.nibras.app.common.jdbc.AutoId;
import ak.dev.nibras.app.common.jdbc.BeforeInsert;
import org.springframework.data.relational.core.mapping.Column;
import org.springframework.data.annotation.Id;
import org.springframework.data.relational.core.mapping.InsertOnlyProperty;
import org.springframework.data.relational.core.mapping.Table;
import ak.dev.nibras.app.moderation.enums.ModerationLabel;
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
 * A hand-reviewed regression case every candidate model must still get right
 * before promotion (MODERATION_ROADMAP.md §17, "golden set").
 *
 * <p>Separate from {@link ModerationTrainingExample} on purpose: a golden case is
 * never trained on. Training on it would make the regression suite measure
 * memorisation instead of generalisation, and the suite would stop catching the
 * thing it exists to catch.</p>
 */
@Table("moderation_golden_cases")
@Getter
@Setter
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class ModerationGoldenCase {

    @Id
    @AutoId
    @Column("id")
    private UUID id;

    @Column("text")
    private String text;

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

    /** Why this case is in the suite — "leetspeak evasion", "reclaimed slur", … */
    @Column("note")
    private String note;

    @Column("added_by")
    private UUID addedBy;

    @Column("added_at")
    @InsertOnlyProperty
    private LocalDateTime addedAt;

    @BeforeInsert
    void onCreate() {
        if (addedAt == null) addedAt = LocalDateTime.now();
    }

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
}
