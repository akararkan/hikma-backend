package ak.dev.nibras.app.guest.api;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Opaque keyset cursor: base64url (no padding) of {@code tag|part|part...}. Decoding VALIDATES every part by type (long, uuid,
 * instant, word); anything else is a {@link BadCursor}. A cursor is never concatenated into SQL; the parsed values are passed as named
 * parameters.
 */
public final class GuestCursor {

    private GuestCursor() { }

    public static final class BadCursor extends RuntimeException {
        public BadCursor() { super("bad cursor", null, false, false); }
    }

    private static final int MAX_LEN = 300;
    private static final Pattern B64URL = Pattern.compile("^[A-Za-z0-9_-]{1,%d}$".formatted(MAX_LEN));
    private static final Pattern WORD = Pattern.compile("^[a-z]{1,8}$");
    private static final Pattern LONG = Pattern.compile("^-?[0-9]{1,18}$");

    public static String encode(String tag, Object... parts) {
        StringBuilder sb = new StringBuilder(tag);
        for (Object p : parts) sb.append('|').append(p instanceof Instant i ? i.toString() : String.valueOf(p));
        return Base64.getUrlEncoder().withoutPadding().encodeToString(sb.toString().getBytes(StandardCharsets.UTF_8));
    }

    /** The parts after the tag, as strings that already passed the shape check of {@code types}: w = word, l = long, u = uuid, t = instant. */
    public static List<String> decode(String raw, String expectedTag, String types) {
        if (raw == null || !B64URL.matcher(raw).matches()) throw new BadCursor();
        String s;
        try {
            s = new String(Base64.getUrlDecoder().decode(raw), StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            throw new BadCursor();
        }
        String[] a = s.split("\\|", -1);
        if (a.length != types.length() + 1 || !a[0].equals(expectedTag)) throw new BadCursor();
        List<String> out = new ArrayList<>();
        for (int i = 0; i < types.length(); i++) {
            String v = a[i + 1];
            boolean ok;
            switch (types.charAt(i)) {
                case 'w' -> ok = WORD.matcher(v).matches();
                case 'l' -> ok = LONG.matcher(v).matches();
                case 'u' -> ok = parseUuid(v) != null;
                case 't' -> ok = parseInstant(v) != null;
                default -> ok = false;
            }
            if (!ok) throw new BadCursor();
            out.add(v);
        }
        return out;
    }

    public static UUID parseUuid(String v) {
        if (v == null || v.length() != 36) return null;
        try {
            return UUID.fromString(v);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    public static Instant parseInstant(String v) {
        if (v == null || v.length() > 40) return null;
        try {
            return Instant.parse(v);
        } catch (Exception e) {
            return null;
        }
    }
}
