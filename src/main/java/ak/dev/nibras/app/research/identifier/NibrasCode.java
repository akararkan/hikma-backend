package ak.dev.nibras.app.research.identifier;

import java.util.Locale;
import java.util.OptionalLong;

/**
 * The public code every research paper carries, e.g. {@code NIBRAS-0K7M-9QX2-4DHT} (owner, 2026-12-27: "we don't
 * need IRC, change it to Nibras, and give it a code for trillions of research; every code must be unique and
 * automatically given").
 *
 * <h2>Shape</h2>
 * {@code NIBRAS-} and twelve characters in three groups of four, from the Crockford base-32 alphabet
 * ({@code 0-9 A-Z} without {@code I L O U}, so nothing reads as another letter):
 * <ul>
 *   <li>eleven characters carry the paper's number;</li>
 *   <li>the last one is a check character (Luhn mod 32): one mistyped character always fails the check.</li>
 * </ul>
 *
 * <h2>Unique by construction</h2>
 * The number comes from the database sequence {@code research_irc_seq} (one per paper, never reused). It goes through
 * a fixed four-round Feistel permutation of 54 bits before it is written out. A Feistel network is a one-to-one
 * mapping, so two different numbers can never give the same code; no lookup or retry is needed. It only stops
 * consecutive papers from getting look-alike codes. It is <b>not</b> a secret and gives no security. The
 * {@code irc_id} column's UNIQUE constraint stays as the last guard.
 *
 * <h2>Room</h2>
 * 2<sup>54</sup> = 18,014,398,509,481,984 codes: about eighteen thousand trillion papers.
 *
 * <p><b>Never change the constants below.</b> Codes are permanent: a different key or alphabet would give every
 * future paper a code that clashes with the rules of the ones already printed. {@code NibrasCodeTest} pins sample
 * codes so a change fails the build.
 */
public final class NibrasCode {

    public static final String PREFIX = "NIBRAS-";

    private static final char[] ALPHABET = "0123456789ABCDEFGHJKMNPQRSTVWXYZ".toCharArray();
    private static final int BASE = ALPHABET.length;           // 32
    private static final int DATA_CHARS = 11;                  // 55 bits of room; the permutation uses 54
    private static final int HALF_BITS = 27;
    private static final long HALF_MASK = (1L << HALF_BITS) - 1;

    /** How many papers can get a code: sequence numbers 1 … CAPACITY − 1. */
    public static final long CAPACITY = 1L << (2 * HALF_BITS);

    private static final long[] ROUND_KEYS = {
            0x4E49425241535F31L, 0x9E3779B97F4A7C15L, 0xC2B2AE3D27D4EB4FL, 0x165667B19E3779F9L,
    };

    private NibrasCode() {}

    /** The code for a paper's sequence number. */
    public static String of(long sequenceNumber) {
        if (sequenceNumber < 1 || sequenceNumber >= CAPACITY) {
            throw new IllegalArgumentException("research sequence number out of range: " + sequenceNumber);
        }
        long v = permute(sequenceNumber);
        char[] data = new char[DATA_CHARS];
        for (int i = DATA_CHARS - 1; i >= 0; i--) {
            data[i] = ALPHABET[(int) (v & (BASE - 1))];
            v >>>= 5;
        }
        String body = new String(data) + ALPHABET[checkValue(data)];
        return PREFIX + body.substring(0, 4) + '-' + body.substring(4, 8) + '-' + body.substring(8, 12);
    }

    /**
     * The sequence number a code stands for, or empty when it is not a valid code. Forgiving the way people type: any
     * case, with or without the prefix, hyphens or spaces, and O/I/L read as 0/1/1.
     */
    public static OptionalLong decode(String code) {
        if (code == null) return OptionalLong.empty();
        String s = code.trim().toUpperCase(Locale.ROOT).replace("-", "").replace(" ", "");
        if (s.startsWith("NIBRAS")) s = s.substring("NIBRAS".length());
        if (s.length() != DATA_CHARS + 1) return OptionalLong.empty();
        char[] chars = s.replace('O', '0').replace('I', '1').replace('L', '1').toCharArray();
        long v = 0;
        for (int i = 0; i < DATA_CHARS; i++) {
            int d = indexOf(chars[i]);
            if (d < 0) return OptionalLong.empty();
            v = (v << 5) | d;
        }
        char[] data = java.util.Arrays.copyOf(chars, DATA_CHARS);
        if (indexOf(chars[DATA_CHARS]) != checkValue(data)) return OptionalLong.empty();
        if (v >= CAPACITY) return OptionalLong.empty();
        long seq = unpermute(v);
        return seq >= 1 ? OptionalLong.of(seq) : OptionalLong.empty();
    }

    public static boolean isValid(String code) {
        return decode(code).isPresent();
    }

    // ── internals ────────────────────────────────────────────────────────────

    static long permute(long x) {
        long left = (x >>> HALF_BITS) & HALF_MASK;
        long right = x & HALF_MASK;
        for (long key : ROUND_KEYS) {
            long next = left ^ round(right, key);
            left = right;
            right = next;
        }
        return (left << HALF_BITS) | right;
    }

    static long unpermute(long y) {
        long left = (y >>> HALF_BITS) & HALF_MASK;
        long right = y & HALF_MASK;
        for (int i = ROUND_KEYS.length - 1; i >= 0; i--) {
            long previous = right ^ round(left, ROUND_KEYS[i]);
            right = left;
            left = previous;
        }
        return (left << HALF_BITS) | right;
    }

    /** SplitMix64's finaliser, cut to one half: every input bit moves about half the output bits. */
    private static long round(long half, long key) {
        long z = (half * 0x9E3779B97F4A7C15L) ^ key;
        z = (z ^ (z >>> 30)) * 0xBF58476D1CE4E5B9L;
        z = (z ^ (z >>> 27)) * 0x94D049BB133111EBL;
        z ^= z >>> 31;
        return z & HALF_MASK;
    }

    /** Luhn mod 32 over the data characters: the value of the check character. */
    static int checkValue(char[] data) {
        int factor = 2;
        int sum = 0;
        for (int i = data.length - 1; i >= 0; i--) {
            int addend = factor * indexOf(data[i]);
            factor = factor == 2 ? 1 : 2;
            sum += addend / BASE + addend % BASE;
        }
        return (BASE - sum % BASE) % BASE;
    }

    private static int indexOf(char c) {
        for (int i = 0; i < BASE; i++) if (ALPHABET[i] == c) return i;
        return -1;
    }
}
