package ak.dev.nibras.app.sharing;

import java.security.SecureRandom;

/**
 * Short, random, unguessable link tokens (brief §12.1): base62, 10 characters by default (≈ 59.5 bits), generated from a
 * {@link SecureRandom} with rejection sampling so every character is uniform. Never derived from a database id.
 */
public final class ShareTokens {

    private ShareTokens() {}

    public static final String ALPHABET = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz";
    public static final int DEFAULT_LENGTH = 10;
    private static final SecureRandom RANDOM = new SecureRandom();

    public static String generate() { return generate(DEFAULT_LENGTH, RANDOM); }

    public static String generate(int length, SecureRandom rnd) {
        if (length < 6 || length > 16) throw new IllegalArgumentException("token length 6..16");
        StringBuilder sb = new StringBuilder(length);
        while (sb.length() < length) {
            int b = rnd.nextInt(256);
            if (b < 248) sb.append(ALPHABET.charAt(b % 62));          // 248 = 62 * 4: no modulo bias
        }
        return sb.toString();
    }

    public static boolean wellFormed(String token) {
        if (token == null || token.length() < 6 || token.length() > 16) return false;
        for (int i = 0; i < token.length(); i++) if (ALPHABET.indexOf(token.charAt(i)) < 0) return false;
        return true;
    }
}
