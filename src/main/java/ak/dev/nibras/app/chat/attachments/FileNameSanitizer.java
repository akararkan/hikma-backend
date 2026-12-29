package ak.dev.nibras.app.chat.attachments;

import java.text.Normalizer;
import java.util.Locale;
import java.util.Set;

/**
 * Turns a client-supplied file name into a safe DISPLAY name (spec §4.4 rule 2). The storage key is always random,
 * so this only protects what people read — and what operating systems later write to disk.
 *
 * <ul>
 *   <li>Removes right-to-left override and every other hidden direction / format character
 *       (U+202A–202E, U+2066–2069, U+200E/F, U+061C, zero-width space, BOM …) — the "invoice‮fdp.exe" trick.
 *       U+200C (ZWNJ) is kept: Persian and Kurdish spelling needs it.</li>
 *   <li>Removes control characters and path/shell-special characters, so a name can never carry a path.</li>
 *   <li>Removes leading/trailing dots and spaces, collapses {@code ..}, defuses Windows reserved device names.</li>
 *   <li>Caps the length in code points and always keeps the extension visible.</li>
 * </ul>
 */
public final class FileNameSanitizer {

    private FileNameSanitizer() {}

    /** @param displayName safe name to show; @param extension lower-case, no dot, "" when none; @param changed anything altered */
    public record Result(String displayName, String extension, boolean changed) {}

    private static final int MAX_EXT = 12;
    private static final String FALLBACK = "file";
    private static final Set<String> RESERVED = Set.of("con", "prn", "aux", "nul",
            "com1", "com2", "com3", "com4", "com5", "com6", "com7", "com8", "com9",
            "lpt1", "lpt2", "lpt3", "lpt4", "lpt5", "lpt6", "lpt7", "lpt8", "lpt9");

    public static Result sanitize(String raw, int maxCodePoints) {
        if (raw == null) return new Result(FALLBACK, "", true);
        int cap = Math.max(16, maxCodePoints);
        String s = Normalizer.normalize(raw, Normalizer.Form.NFC);

        StringBuilder sb = new StringBuilder(s.length());
        s.codePoints().forEach(cp -> {
            int type = Character.getType(cp);
            if (cp == 0x200C) { sb.appendCodePoint(cp); return; }                       // ZWNJ: legitimate in fa/ckb
            if (cp == '\t' || cp == '\n' || cp == 0x0B || cp == '\f' || cp == '\r' || cp == 0x85) { sb.append(' '); return; }   // line breaks read as a space
            if (type == Character.FORMAT || type == Character.CONTROL
                    || type == Character.LINE_SEPARATOR || type == Character.PARAGRAPH_SEPARATOR
                    || type == Character.PRIVATE_USE || type == Character.SURROGATE
                    || type == Character.UNASSIGNED) return;                             // hidden / control: drop
            if (cp == '/' || cp == '\\' || cp == ':' || cp == '*' || cp == '?' || cp == '"'
                    || cp == '<' || cp == '>' || cp == '|' || cp == 0) { sb.append('_'); return; }
            if (Character.isWhitespace(cp) || type == Character.SPACE_SEPARATOR) { sb.append(' '); return; }
            sb.appendCodePoint(cp);
        });

        String t = sb.toString().replaceAll(" {2,}", " ").trim();
        while (t.contains("..")) t = t.replace("..", ".");
        t = stripEdges(t);
        if (t.isEmpty()) return new Result(FALLBACK, "", true);

        // split the LAST dot; a "name" that is only an extension (".bashrc") has no extension
        int dot = t.lastIndexOf('.');
        String base = t;
        String ext = "";
        if (dot > 0 && dot < t.length() - 1) {
            String candidate = t.substring(dot + 1);
            if (candidate.codePointCount(0, candidate.length()) <= MAX_EXT && candidate.indexOf(' ') < 0) {
                base = t.substring(0, dot);
                ext = candidate;
            }
        }
        base = stripEdges(base);
        if (base.isEmpty()) base = FALLBACK;
        if (RESERVED.contains(base.toLowerCase(Locale.ROOT))) base = "_" + base;

        int extLen = ext.isEmpty() ? 0 : ext.codePointCount(0, ext.length()) + 1;
        int budget = Math.max(1, cap - extLen);
        if (base.codePointCount(0, base.length()) > budget) {
            base = stripEdges(base.substring(0, base.offsetByCodePoints(0, budget)));
            if (base.isEmpty()) base = FALLBACK;
        }
        String display = ext.isEmpty() ? base : base + "." + ext;
        return new Result(display, ext.toLowerCase(Locale.ROOT), !display.equals(raw));
    }

    private static String stripEdges(String v) {
        int a = 0, b = v.length();
        while (a < b && (v.charAt(a) == '.' || v.charAt(a) == ' ')) a++;
        while (b > a && (v.charAt(b - 1) == '.' || v.charAt(b - 1) == ' ')) b--;
        return v.substring(a, b);
    }
}
