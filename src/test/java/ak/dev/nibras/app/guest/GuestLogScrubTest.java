package ak.dev.nibras.app.guest;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Log scrub (docs/guest/BRIEF.md Phase 7, AC22): nothing under {@code ak.dev.nibras.app.guest} (the public API, the report form, the limiter, the
 * projector) may hand an address, guest id, search text, token, cursor, e-mail or report text to a logger. A source scan: every {@code log.<level>(...)}
 * call is cut out (balanced parentheses, string literals aware); the identifiers in its ARGUMENTS (the fixed message text is ignored) are split into
 * camel-case words and refused when one of them is in {@link #FORBIDDEN}. The allow-list is EMPTY on purpose: fix the log call, do not add to the list.
 */
class GuestLogScrubTest {

    private static final Path ROOT = Paths.get("src/main/java/ak/dev/nibras/app/guest");
    static final Set<String> ALLOW = Set.of();                                  // empty on purpose

    /** Words (lower case, camel-case parts) that must never be in a log argument. */
    static final Set<String> FORBIDDEN = Set.of("ip", "ips", "addr", "address", "remote", "q", "query", "text", "token", "cursor", "email", "mail",
            "details", "body", "caption", "comment", "password", "secret", "key", "pepper", "header", "headers", "cookie", "authorization", "uri", "url", "path", "username");

    private static final Pattern CALL = Pattern.compile("\\b(?:log|logger|LOG)\\s*\\.\\s*(?:trace|debug|info|warn|error)\\s*\\(");
    private static final Pattern IDENT = Pattern.compile("[A-Za-z_][A-Za-z0-9_]*");

    record Hit(String file, int line, String word, String call) {
        @Override public String toString() { return file + ":" + line + "  [" + word + "]  " + call; }
    }

    static List<Hit> scan(String file, String src) {
        List<Hit> hits = new ArrayList<>();
        Matcher m = CALL.matcher(src);
        while (m.find()) {
            int open = m.end() - 1, close = matching(src, open);
            if (close < 0) continue;
            String args = src.substring(open + 1, close);
            String code = stripLiterals(args);
            Matcher id = IDENT.matcher(code);
            while (id.find()) {
                for (String w : words(id.group())) {
                    boolean forbidden = FORBIDDEN.contains(w);
                    if (!forbidden && w.equals("guest")) {                          // guest + id (guestId, GUEST_ID, guest_id)
                        String after = code.substring(id.start()).toLowerCase(Locale.ROOT).replace("_", "");
                        forbidden = after.startsWith("guestid");
                    }
                    if (forbidden && !ALLOW.contains(file + ":" + w))
                        hits.add(new Hit(file, 1 + (int) src.substring(0, m.start()).chars().filter(c -> c == '\n').count(), w, src.substring(m.start(), close + 1).replaceAll("\\s+", " ")));
                }
            }
        }
        return hits;
    }

    /** Index of the parenthesis that closes the one at {@code open}; string and char literals are skipped. */
    static int matching(String s, int open) {
        int depth = 0;
        for (int i = open; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '"') {
                if (s.startsWith("\"\"\"", i)) { int e = s.indexOf("\"\"\"", i + 3); if (e < 0) return -1; i = e + 2; continue; }
                i++;
                while (i < s.length() && s.charAt(i) != '"') { if (s.charAt(i) == '\\') i++; i++; }
            } else if (c == '\'') {
                i++;
                while (i < s.length() && s.charAt(i) != '\'') { if (s.charAt(i) == '\\') i++; i++; }
            } else if (c == '(') depth++;
            else if (c == ')' && --depth == 0) return i;
        }
        return -1;
    }

    static String stripLiterals(String s) {
        return s.replaceAll("\"\"\"[\\s\\S]*?\"\"\"", " ").replaceAll("\"(?:[^\"\\\\]|\\\\.)*\"", " ").replaceAll("'(?:[^'\\\\]|\\\\.)'", " ");
    }

    static List<String> words(String ident) {
        List<String> out = new ArrayList<>();
        for (String part : ident.split("_")) {
            for (String w : part.split("(?<=[a-z0-9])(?=[A-Z])|(?<=[A-Z])(?=[A-Z][a-z])")) if (!w.isEmpty()) out.add(w.toLowerCase(Locale.ROOT));
        }
        return out;
    }

    static List<Path> sources() throws IOException {
        try (Stream<Path> s = Files.walk(ROOT)) { return s.filter(p -> p.toString().endsWith(".java")).sorted().toList(); }
    }

    @Test
    void noLogCallInTheGuestPackageNamesAnAddressIdTextTokenCursorEmailOrDetails() throws IOException {
        List<Hit> hits = new ArrayList<>();
        int calls = 0;
        for (Path p : sources()) {
            String src = Files.readString(p, StandardCharsets.UTF_8);
            calls += (int) CALL.matcher(src).results().count();
            hits.addAll(scan(ROOT.getParent().relativize(p).toString(), src));
        }
        assertThat(calls).as("sanity: the scan must see the log calls of the package").isGreaterThan(3);
        assertThat(ALLOW).as("the allow-list stays empty").isEmpty();
        assertThat(hits).as("log calls that mention an address, guest id, search text, token, cursor, e-mail or report text").isEmpty();
    }

    @Test
    void theReportEndpointAndItsServicesNeverLogOrPrint() throws IOException {
        for (String f : new String[]{"report/GuestReportController.java", "report/PublicReportService.java", "report/PublicReportRequest.java", "report/GuestReportTargets.java"}) {
            String src = Files.readString(ROOT.resolve(f), StandardCharsets.UTF_8);
            assertThat(CALL.matcher(src).find()).as("%s has no log call at all", f).isFalse();
            assertThat(src).as(f).doesNotContain("System.out").doesNotContain("System.err").doesNotContain("printStackTrace").doesNotContain("@Slf4j");
        }
    }

    @Test
    void noPrintingAnywhereInThePackage() throws IOException {
        for (Path p : sources()) {
            String src = Files.readString(p, StandardCharsets.UTF_8);
            assertThat(src).as(p.toString()).doesNotContain("System.out").doesNotContain("System.err").doesNotContain("printStackTrace");
        }
    }

    // ───────────── the scanner itself must be able to fail ─────────────

    @Test
    void theScannerFlagsWhatItShouldAndAcceptsConstantMessages() {
        assertThat(scan("x", "log.info(\"seen {}\", clientIp);")).hasSize(1);
        assertThat(scan("x", "log.warn(\"x\", e.getClass().getSimpleName(), guestId);")).hasSize(1);
        assertThat(scan("x", "log.debug(\"x {}\", req.getHeader(\"X-Guest-Id\"));")).isNotEmpty();         // header
        assertThat(scan("x", "log.error(\"x {} {}\",\n   q,\n   cursor);")).hasSize(2);
        assertThat(scan("x", "log.info(\"x {}\", report.details());")).hasSize(1);
        assertThat(scan("x", "log.info(\"x {}\", payload.token());")).hasSize(1);
        assertThat(scan("x", "log.info(\"x {}\", EMAIL_ADDRESS);")).isNotEmpty();
        assertThat(scan("x", "log.info(\"a guest id, an ip, a query, a cursor: nothing here\");")).isEmpty();      // message text is not an argument
        assertThat(scan("x", "log.warn(\"[GUEST] a public request failed: {}\", e.getClass().getSimpleName());")).isEmpty();
        assertThat(scan("x", "log.info(\"count {}\", rows.size(), \"x)\" + (1));")).isEmpty();                     // parentheses in literals
        assertThat(scan("x", "log.warn(\"tip\" + description);")).isEmpty();                                       // 'ip' inside a word is not the word ip
    }
}
