package ak.dev.nibras.app.user.entity;

import ak.dev.nibras.app.knowledge.entity.Topic;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import org.springframework.data.annotation.Id;
import org.springframework.data.annotation.Transient;
import org.springframework.data.relational.core.mapping.Column;
import org.springframework.data.relational.core.mapping.Table;

import java.util.UUID;

/** A topic a scholar / researcher declares as a specialization, in display order. */
@Table("user_topic_specializations")
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class UserTopicSpecialization {

    @Id
    private UserTopicSpecializationId id;

    @Column("display_order")
    @Builder.Default
    private int displayOrder = 0;

    /** The topic row. Not a column — loaded with the profile by {@code UserProfileHydrator}. */
    @Transient
    private Topic topic;

    public static UserTopicSpecialization of(UUID profileId, Topic topic, int displayOrder) {
        return UserTopicSpecialization.builder()
                .id(new UserTopicSpecializationId(profileId, topic.getId()))
                .topic(topic)
                .displayOrder(displayOrder)
                .build();
    }
}
