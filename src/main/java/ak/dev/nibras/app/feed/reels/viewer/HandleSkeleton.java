package ak.dev.nibras.app.feed.reels.viewer;

import java.text.Normalizer;
import java.util.Locale;

/**
 * Look-alike ("confusable") skeletons for handles, in the spirit of Unicode TR39 §4. Nibras handles are restricted
 * to {@code [a-zA-Z0-9._-]}, so the realistic attacks are digit/letter swaps ({@code 0↔o}, {@code 1/i/l}),
 * multi-letter shapes ({@code rn→m}, {@code vv→w}, {@code cl→d}) and separator games ({@code sara.k} vs
 * {@code sara_k}). Non-Latin input (Cyrillic/Greek homoglyphs) is folded too, in case a handle path ever accepts
 * it. Two handles with the same skeleton are look-alikes.
 *
 * <p><b>Limit:</b> this is a targeted mapping, not the full TR39 confusables table; it covers what the handle
 * alphabet can express. Pure and thread-safe.</p>
 */
public final class HandleSkeleton {

    private HandleSkeleton() { }

    public static String of(String handle) {
        if (handle == null) return "";
        String s = Normalizer.normalize(handle, Normalizer.Form.NFKD).toLowerCase(Locale.ROOT);
        StringBuilder b = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); ) {
            int cp = s.codePointAt(i);
            i += Character.charCount(cp);
            if (Character.getType(cp) == Character.NON_SPACING_MARK) continue;   // é → e
            String m = map(cp);
            if (m != null) b.append(m);
        }
        String out = b.toString();
        // multi-letter shapes, applied until stable
        String prev;
        do {
            prev = out;
            out = out.replace("rn", "m").replace("vv", "w").replace("cl", "d");
        } while (!out.equals(prev));
        return out;
    }

    public static boolean confusable(String a, String b) {
        if (a == null || b == null) return false;
        return !a.equalsIgnoreCase(b) && of(a).equals(of(b));
    }

    private static String map(int cp) {
        return switch (cp) {
            case '.', '_', '-', ' ' -> "";                                   // separators do not distinguish
            case '0', 'о', 'ο', 'σ', 'օ' -> "o";                             // digit zero, Cyrillic о, Greek ο/σ
            case '1', 'i', 'l', '|', 'ı', 'і', 'ӏ', 'ι', 'ǀ', '!' -> "l";
            case '3' -> "e";
            case '4' -> "a";
            case '5' -> "s";
            case '7' -> "t";
            case '8' -> "b";
            case '9' -> "g";
            case 'а', 'α' -> "a";
            case 'е', 'ε' -> "e";
            case 'р', 'ρ' -> "p";
            case 'с' -> "c";
            case 'у', 'γ' -> "y";
            case 'х', 'χ' -> "x";
            case 'к', 'κ' -> "k";
            case 'м' -> "m";
            case 'т', 'τ' -> "t";
            case 'н', 'η' -> "n";
            case 'в', 'β' -> "b";
            case 'ν' -> "v";
            case 'ԁ' -> "d";
            case 'ѕ' -> "s";
            case 'ј' -> "j";
            case 'ԛ' -> "q";
            case 'ԝ', 'ω' -> "w";
            default -> cp < 128 && Character.isLetterOrDigit(cp) ? String.valueOf((char) cp) : (Character.isLetterOrDigit(cp) ? new String(Character.toChars(cp)) : "");
        };
    }
}
