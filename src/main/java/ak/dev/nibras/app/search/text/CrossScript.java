package ak.dev.nibras.app.search.text;

import lombok.extern.slf4j.Slf4j;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.*;

/**
 * Cross-script search for Sorani Kurdish (docs/search/TAG_SEARCH.md §4.2, optional stage): a query typed in Kurdish Latin
 * letters also finds Arabic-script Sorani text and the reverse, by transliterating the query tokens and adding them as a
 * LOWER-weight expansion (the engine's FUZZY stage — never the strict match).
 *
 * <p>The letter table is a versioned resource ({@code search/transliteration/*.tsv}) and the shipped one is a DRAFT that
 * needs native-speaker review, so the feature is OFF by default ({@code nibras.search.cross-script.enabled=false}).
 * Ambiguous letters (و = w/u, ی = y/î) expand to a bounded number of variants. Pure and thread-safe once loaded.</p>
 */
@Slf4j
public final class CrossScript {

    /** One loaded table. */
    public record Table(String name, Map<String, List<String>> arabicToLatin, Map<String, String> latinToArabic, int maxArabicLen, int maxLatinLen) {
        public boolean empty() { return arabicToLatin.isEmpty(); }
    }

    private static volatile Table cached;

    private CrossScript() { }

    /** Loads (once) the table named by configuration; an unreadable table yields an empty one (the feature then does nothing). */
    public static Table table(String resource) {
        Table t = cached;
        if (t != null && t.name().equals(resource)) return t;
        synchronized (CrossScript.class) {
            if (cached != null && cached.name().equals(resource)) return cached;
            cached = load(resource);
            return cached;
        }
    }

    static Table load(String resource) {
        Map<String, List<String>> a2l = new HashMap<>();
        Map<String, String> l2a = new HashMap<>();
        int maxA = 1, maxL = 1;
        try (InputStream in = CrossScript.class.getClassLoader().getResourceAsStream(resource)) {
            if (in == null) { log.warn("[SEARCH] cross-script table {} not found — cross-script search does nothing", resource); return new Table(resource, Map.of(), Map.of(), 1, 1); }
            BufferedReader r = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
            String line;
            while ((line = r.readLine()) != null) {
                if (line.isBlank() || line.startsWith("#")) continue;
                String[] p = line.split("\t", -1);
                if (p[0].equals("<") && p.length >= 2) {                    // latin-only rule: "<", latin, arabic
                    String lat = p[1].trim().toLowerCase(Locale.ROOT);
                    if (!lat.isEmpty()) { l2a.putIfAbsent(lat, p.length > 2 ? p[2].trim() : ""); maxL = Math.max(maxL, lat.length()); }
                    continue;
                }
                String ar = p[0].trim();
                if (ar.isEmpty()) continue;
                List<String> alts = new ArrayList<>();
                if (p.length > 1) for (String alt : p[1].split("\\|")) alts.add(alt.trim().toLowerCase(Locale.ROOT));
                if (alts.isEmpty()) alts.add("");
                a2l.put(ar, List.copyOf(alts));
                maxA = Math.max(maxA, ar.length());
                if (!alts.get(0).isEmpty()) { l2a.putIfAbsent(alts.get(0), ar); maxL = Math.max(maxL, alts.get(0).length()); }
            }
        } catch (Exception e) {
            log.warn("[SEARCH] cross-script table {} unreadable: {}", resource, e.getMessage());
            return new Table(resource, Map.of(), Map.of(), 1, 1);
        }
        return new Table(resource, Map.copyOf(a2l), Map.copyOf(l2a), maxA, maxL);
    }

    /** True when the token is (mostly) Arabic script. */
    static boolean arabicScript(String s) {
        int ar = 0, lat = 0;
        for (int i = 0; i < s.length(); i++) {
            Character.UnicodeScript sc = Character.UnicodeScript.of(s.codePointAt(i));
            if (sc == Character.UnicodeScript.ARABIC) ar++; else if (sc == Character.UnicodeScript.LATIN) lat++;
        }
        return ar > lat;
    }

    /**
     * The other-script spellings of these query tokens, strict-normalized, de-duplicated, at most {@code maxVariants} per token
     * and never the token itself. Empty for an empty table.
     */
    public static List<String> expand(Table t, Collection<String> tokens, int maxVariants) {
        if (t == null || t.empty() || tokens == null) return List.of();
        LinkedHashSet<String> out = new LinkedHashSet<>();
        for (String tok : tokens) {
            if (tok == null || tok.length() < 2) continue;
            List<String> forms = arabicScript(tok) ? toLatin(t, tok, Math.max(1, maxVariants)) : List.of(toArabic(t, tok));
            for (String f : forms) {
                String n = TextNormalizer.strict(f);
                if (n.length() >= 2 && !n.equals(TextNormalizer.strict(tok))) out.add(n);
            }
        }
        return List.copyOf(out);
    }

    /** Arabic script → Latin; ambiguous letters branch, bounded by {@code max} results. Unknown characters pass through. */
    public static List<String> toLatin(Table t, String s, int max) {
        List<StringBuilder> acc = new ArrayList<>(List.of(new StringBuilder()));
        int i = 0;
        while (i < s.length()) {
            List<String> alts = null;
            int used = 1;
            for (int len = Math.min(t.maxArabicLen(), s.length() - i); len >= 1; len--) {
                List<String> m = t.arabicToLatin().get(s.substring(i, i + len));
                if (m != null) { alts = m; used = len; break; }
            }
            if (alts == null) { for (StringBuilder b : acc) b.append(s.charAt(i)); i++; continue; }
            List<StringBuilder> next = new ArrayList<>();
            for (StringBuilder b : acc) for (String alt : alts) { if (next.size() >= max) break; next.add(new StringBuilder(b).append(alt)); }
            acc = next;
            i += used;
        }
        return acc.stream().map(StringBuilder::toString).distinct().toList();
    }

    /** Latin → Arabic script, longest match first; unknown characters pass through (lowercased). */
    public static String toArabic(Table t, String s) {
        String in = s.toLowerCase(Locale.ROOT);
        StringBuilder out = new StringBuilder();
        int i = 0;
        while (i < in.length()) {
            String hit = null;
            int used = 1;
            for (int len = Math.min(t.maxLatinLen(), in.length() - i); len >= 1; len--) {
                String m = t.latinToArabic().get(in.substring(i, i + len));
                if (m != null) { hit = m; used = len; break; }
            }
            if (hit == null) { out.append(in.charAt(i)); i++; } else { out.append(hit); i += used; }
        }
        return out.toString();
    }
}
