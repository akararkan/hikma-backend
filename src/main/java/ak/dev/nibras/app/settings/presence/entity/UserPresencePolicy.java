package ak.dev.nibras.app.settings.presence.entity;

import org.springframework.data.relational.core.mapping.Column;
import org.springframework.data.annotation.Id;
import org.springframework.data.relational.core.mapping.Table;
import ak.dev.nibras.app.settings.presence.enums.PresencePolicy;
import lombok.*;

import java.util.UUID;

/**
 * Three-way presence visibility policy (spec §7). Refines the existing boolean
 * {@code ChatUserSettings.lastSeenVisible} into Everyone/Friends/Nobody.
 *
 * <p>The current presence enforcement in {@code PresenceService} reads the
 * boolean; this row is the richer source of truth. The
 * {@code PresencePolicyService} mirrors {@code NOBODY} onto that boolean so the
 * existing hot-path enforcement immediately honours a full hide; the FRIENDS
 * refinement is applied by {@code PresencePolicyService.lastSeenVisibleTo}.</p>
 */
@Table("user_presence_policy")
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class UserPresencePolicy {

    @Id
    @Column("user_id")
    private UUID userId;

    @Column("online_status_policy")
    @Builder.Default
    private PresencePolicy onlineStatusPolicy = PresencePolicy.EVERYONE;

    @Column("last_seen_policy")
    @Builder.Default
    private PresencePolicy lastSeenPolicy = PresencePolicy.EVERYONE;

    public static UserPresencePolicy defaultsFor(UUID userId) {
        return UserPresencePolicy.builder().userId(userId).build();
    }
}
