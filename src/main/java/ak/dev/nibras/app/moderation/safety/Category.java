package ak.dev.nibras.app.moderation.safety;

import java.util.Locale;
import java.util.Optional;

/**
 * The harm categories of the second-opinion layer (spec §4.1). SEXUAL is the only one both models can
 * see; DANGEROUS and VIOLENCE are scored by ShieldGemma 2 alone.
 */
public enum Category {
    SEXUAL("sexually_explicit"),
    DANGEROUS("dangerous_content"),
    VIOLENCE("violence_gore");

    private final String policyKey;

    Category(String policyKey) { this.policyKey = policyKey; }

    /** The key the wrapper service uses for this policy in requests and responses. */
    public String policyKey() { return policyKey; }

    public static Optional<Category> fromPolicyKey(String key) {
        if (key == null) return Optional.empty();
        String k = key.toLowerCase(Locale.ROOT);
        for (Category c : values()) if (c.policyKey.equals(k)) return Optional.of(c);
        return Optional.empty();
    }
}
