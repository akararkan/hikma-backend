package ak.dev.nibras.app.moderation.workflow;

import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Key arithmetic for the quarantine vault. An unapproved asset's PUBLIC-prefix objects ({@code media/{id}/…},
 * {@code images/{id}/…}, {@code videos/{id}/…}) are moved under {@code quarantine/} — a prefix the CDN host must not
 * expose — and moved back on approval. Pure and static so the storage layer (read fallback) and the vault share one
 * definition.
 */
public final class QuarantineKeys {

    public static final String PREFIX = "quarantine/";
    /** The public asset-scoped prefixes the CDN can serve in BUCKET mode. */
    public static final List<String> PUBLIC_PREFIXES = List.of("media/", "images/", "videos/");

    private static final Pattern ASSET_KEY = Pattern.compile(
            "^(?:media|images|videos)/([0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12})/");

    private QuarantineKeys() {}

    /** A key the vault may move: an asset-scoped public key that is not already sealed. */
    public static boolean sealable(String key) {
        return key != null && !key.startsWith(PREFIX) && ASSET_KEY.matcher(key).find();
    }

    public static boolean sealed(String key) { return key != null && key.startsWith(PREFIX); }

    public static String toSealed(String publicKey) { return PREFIX + publicKey; }

    public static String toPublic(String sealedKey) { return sealedKey.substring(PREFIX.length()); }

    public static Optional<UUID> assetOf(String key) {
        if (key == null) return Optional.empty();
        String k = sealed(key) ? toPublic(key) : key;
        Matcher m = ASSET_KEY.matcher(k);
        return m.find() ? Optional.of(UUID.fromString(m.group(1))) : Optional.empty();
    }

    /** The listing prefixes of one asset, public side. */
    public static List<String> publicPrefixesOf(UUID assetId) {
        return PUBLIC_PREFIXES.stream().map(p -> p + assetId + "/").toList();
    }
}
