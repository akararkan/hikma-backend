package ak.dev.nibras.app.chat.location;

/** Removes control, format (bidi override etc.) and private-use characters from short user text; keeps ZWNJ. */
public final class TextHygiene {

    private TextHygiene() {}

    public static String clean(String s, int maxCodePoints) {
        if (s == null) return null;
        StringBuilder sb = new StringBuilder(s.length());
        s.codePoints().forEach(cp -> {
            int t = Character.getType(cp);
            if (cp == 0x200C) { sb.appendCodePoint(cp); return; }
            if (t == Character.CONTROL || t == Character.FORMAT || t == Character.PRIVATE_USE || t == Character.SURROGATE
                    || t == Character.LINE_SEPARATOR || t == Character.PARAGRAPH_SEPARATOR || t == Character.UNASSIGNED) return;
            sb.appendCodePoint(cp);
        });
        String out = sb.toString().strip();
        if (out.codePointCount(0, out.length()) > maxCodePoints) out = out.substring(0, out.offsetByCodePoints(0, maxCodePoints));
        return out.isEmpty() ? null : out;
    }
}
