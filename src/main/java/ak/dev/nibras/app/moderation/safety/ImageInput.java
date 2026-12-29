package ak.dev.nibras.app.moderation.safety;

import java.security.MessageDigest;
import java.util.HexFormat;

/** Image bytes handed to a classifier — never a URL (spec rule 3). {@code sha256} keys the result cache. */
public record ImageInput(byte[] bytes, String sha256, String label) {

    public static ImageInput of(byte[] bytes, String label) {
        return new ImageInput(bytes, sha256Hex(bytes), label);
    }

    public static String sha256Hex(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
