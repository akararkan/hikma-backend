package ak.dev.nibras.app.moderation.text.service;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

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

import static ak.dev.nibras.app.moderation.text.service.TextModFakes.WORD_1;
import static ak.dev.nibras.app.moderation.text.service.TextModRig.ENGLISH;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * No text, word, score or hash in a log or a metric (DESIGN section 9). Two guards: a scan of every {@code log.*(...)} call under
 * {@code moderation/text} (its arguments may not name text, a word, a term, a score, a hash, a key, a note ...), and a run of the whole pipeline with
 * the logs and the meter registry captured, which must not contain the text, the listed word, the person's id or the hash.
 */
class TextModLogScrubTest {

    private static final Path ROOT = Paths.get("src/main/java/ak/dev/nibras/app/moderation/text");

    static final Set<String> FORBIDDEN = Set.of("text", "texts", "body", "term", "terms", "word", "words", "skeleton", "snippet", "content", "note", "piece", "pieces", "chunk", "chunks",
            "score", "scores", "hash", "key", "token", "query", "email", "ip", "password", "secret", "line", "lines", "candidate", "candidates", "allowed", "username", "bio");

    private static final Pattern CALL = Pattern.compile("\\b(?:log|logger|LOG)\\s*\\.\\s*(?:trace|debug|info|warn|error)\\s*\\(");
    private static final Pattern IDENT = Pattern.compile("[A-Za-z_][A-Za-z0-9_]*");

    record Hit(String file, int line, String word) {
        @Override public String toString() { return file + ":" + line + " [" + word + "]"; }
    }

    static List<Hit> scan(String file, String src) {
        List<Hit> hits = new ArrayList<>();
        Matcher m = CALL.matcher(src);
        while (m.find()) {
            int open = m.end() - 1, close = matching(src, open);
            if (close < 0) continue;
            String code = src.substring(open + 1, close).replaceAll("\"\"\"[\\s\\S]*?\"\"\"", " ").replaceAll("\"(?:[^\"\\\\]|\\\\.)*\"", " ");
            Matcher id = IDENT.matcher(code);
            while (id.find()) {
                if (id.group().equals("scoreBucket")) continue;                 // the bucket 0-10 is the one allowed trace of a score
                for (String w : words(id.group())) {
                    if (FORBIDDEN.contains(w)) hits.add(new Hit(file, 1 + (int) src.substring(0, m.start()).chars().filter(c -> c == '\n').count(), w));
                }
            }
        }
        return hits;
    }

    static int matching(String s, int open) {
        int depth = 0;
        for (int i = open; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '"') {
                i++;
                while (i < s.length() && s.charAt(i) != '"') { if (s.charAt(i) == '\\') i++; i++; }
            } else if (c == '(') depth++;
            else if (c == ')' && --depth == 0) return i;
        }
        return -1;
    }

    static List<String> words(String ident) {
        List<String> out = new ArrayList<>();
        for (String part : ident.split("_")) for (String w : part.split("(?<=[a-z0-9])(?=[A-Z])|(?<=[A-Z])(?=[A-Z][a-z])")) if (!w.isEmpty()) out.add(w.toLowerCase(Locale.ROOT));
        return out;
    }

    @Test
    void noLogCallUnderModerationTextNamesTextAWordAScoreAHashOrAKey() throws IOException {
        List<Hit> hits = new ArrayList<>();
        int calls = 0, files = 0;
        try (Stream<Path> s = Files.walk(ROOT)) {
            for (Path p : s.filter(x -> x.toString().endsWith(".java")).sorted().toList()) {
                String src = Files.readString(p, StandardCharsets.UTF_8);
                files++;
                calls += (int) CALL.matcher(src).results().count();
                hits.addAll(scan(ROOT.relativize(p).toString(), src));
                assertThat(src).as(p.toString()).doesNotContain("System.out").doesNotContain("System.err").doesNotContain("printStackTrace");
            }
        }
        assertThat(files).isGreaterThan(30);
        assertThat(calls).as("sanity: the scan sees the log calls").isGreaterThan(10);
        assertThat(hits).isEmpty();
    }

    @Test
    void theScannerCanFail() {
        assertThat(scan("x", "log.info(\"x {}\", text);")).hasSize(1);
        assertThat(scan("x", "log.warn(\"x {}\", req.body());")).hasSize(1);
        assertThat(scan("x", "log.debug(\"x {}\", d.scoreBucket());")).as("a bucket is allowed, a raw score is not").isEmpty();
        assertThat(scan("x", "log.debug(\"x {}\", rawScore);")).hasSize(1);
        assertThat(scan("x", "log.info(\"the text is never here\");")).isEmpty();
    }

    @Test
    void aWholeRunLeavesNoTextWordIdOrHashInTheLogsOrTheMetrics() {
        Logger root = (Logger) LoggerFactory.getLogger("ak.dev.nibras.app.moderation.text");
        Level before = root.getLevel();
        root.setLevel(Level.TRACE);                                      // the most that could ever be logged
        ListAppender<ILoggingEvent> app = new ListAppender<>();
        app.start();
        root.addAppender(app);
        try {
            TextModRig r = new TextModRig();
            r.configStore.all("enforce", 100);
            r.lexiconStore.live(WORD_1, "any", "harassment", 3, "word");
            java.util.UUID user = java.util.UUID.randomUUID();
            String secretText = ENGLISH + " " + WORD_1 + " uniquemarker";
            r.model.score = 0.97;
            r.service.evaluate(r.comment(user, secretText), false);
            r.service.check(user, "comment", secretText, null);
            r.model.throwOnClassify = true;                                // the failure path logs too
            r.service.evaluate(r.comment(user, secretText), false);
            r.decisions.failInsert = true;
            r.service.evaluate(r.comment(user, secretText), false);

            String logs = String.join("\n", app.list.stream().map(ILoggingEvent::getFormattedMessage).toList());
            String meters = r.registry.getMeters().stream().map(m -> m.getId().toString()).reduce("", (a, b) -> a + "\n" + b);
            assertThat(app.list).as("the run did log (the scrub must see something)").isNotEmpty();
            for (String bad : new String[]{"uniquemarker", WORD_1, "ordinary english", user.toString(), "0.97"}) {
                assertThat(logs).as("logs must not contain " + bad).doesNotContain(bad);
                assertThat(meters).as("metrics must not contain " + bad).doesNotContain(bad);
            }
            assertThat(app.list.stream().filter(e -> e.getThrowableProxy() != null)).as("no stack trace (it could carry a message)").isEmpty();
        } finally {
            root.detachAppender(app);
            root.setLevel(before);
        }
    }
}
