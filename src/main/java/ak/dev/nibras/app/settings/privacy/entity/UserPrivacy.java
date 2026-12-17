package ak.dev.nibras.app.settings.privacy.entity;

import org.springframework.data.relational.core.mapping.Column;
import org.springframework.data.annotation.Id;
import org.springframework.data.relational.core.mapping.Table;
import lombok.*;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

/**
 * Per-user field visibility policy (spec §5). One JSONB column
 * {@code privacy = { "BIO": "FRIENDS", "BIRTHDAY": "ONLY_ME", ... }} keyed by
 * {@link ak.dev.nibras.app.settings.privacy.enums.FieldKey} name. A JSONB column is
 * preferred over 25 boolean columns because the key set grows every release and
 * a migration per key is not sustainable. A missing key resolves to the code
 * default ({@code PrivacyDefaults}), never null.
 */
@Table("user_privacy")
@Getter
@Setter
@NoArgsConstructor
public class UserPrivacy {

    @Id
    @Column("user_id")
    private UUID userId;

    /** FieldKey.name() → VisibilityLevel.name(). Stored as raw strings for forward-compat. */
    @Column("privacy")
    @Getter(AccessLevel.NONE)
    @Setter(AccessLevel.NONE)
    private PrivacyPolicyDocument policy = new PrivacyPolicyDocument();

    public Map<String, String> getPolicy() {
        if (policy == null) policy = new PrivacyPolicyDocument();
        return policy.values();
    }

    public void setPolicy(Map<String, String> policy) {
        this.policy = new PrivacyPolicyDocument(policy);
    }

    public static UserPrivacy emptyFor(UUID userId) {
        UserPrivacy up = new UserPrivacy();
        up.setUserId(userId);
        return up;
    }
}
