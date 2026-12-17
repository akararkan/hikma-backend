package ak.dev.nibras.app.user.entity;

import lombok.AllArgsConstructor;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import org.springframework.data.relational.core.mapping.Column;

import java.io.Serializable;
import java.util.UUID;

/** Composite key of {@link UserTopicSpecialization}: one row per (profile, topic). */
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@EqualsAndHashCode
public class UserTopicSpecializationId implements Serializable {

    /** The profile ({@code user_profiles.id}) — the column is historically named {@code user_id}. */
    @Column("user_id")
    private UUID profileId;

    @Column("topic_id")
    private Integer topicId;
}
