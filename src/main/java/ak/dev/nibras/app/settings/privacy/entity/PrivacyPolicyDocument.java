package ak.dev.nibras.app.settings.privacy.entity;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;

import java.util.HashMap;
import java.util.Map;

/**
 * The jsonb document stored in {@code user_privacy.privacy}:
 * {@code { "BIO": "FRIENDS", "BIRTHDAY": "ONLY_ME", ... }}.
 *
 * <p>A dedicated type rather than a bare {@code Map}: Spring Data JDBC does not
 * treat a {@code Map<String, String>} property as one column value (it would be
 * written as its {@code toString()}), whereas a value type with a registered
 * jsonb converter is read and written as a document. Serialises as the plain
 * JSON object, so the stored shape is unchanged.</p>
 */
public final class PrivacyPolicyDocument {

    private final Map<String, String> values;

    public PrivacyPolicyDocument() {
        this(new HashMap<>());
    }

    @JsonCreator
    public PrivacyPolicyDocument(Map<String, String> values) {
        this.values = values == null ? new HashMap<>() : new HashMap<>(values);
    }

    /** The live, mutable key → level map. */
    @JsonValue
    public Map<String, String> values() {
        return values;
    }
}
