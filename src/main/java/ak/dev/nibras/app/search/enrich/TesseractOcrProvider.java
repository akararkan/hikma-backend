package ak.dev.nibras.app.search.enrich;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * OCR through the {@code tesseract} command line. The command is built as an ARGUMENT ARRAY (no shell, no user-controlled
 * strings), runs in a private temp dir that is always cleaned, and is killed on timeout. Confidence is the mean word
 * confidence (0–100) from the TSV output. Installed language data decides what it can read: this machine has {@code eng}
 * only, so Arabic and Kurdish text is NOT recognised — the pipeline's language gate keeps those layers off.
 */
public class TesseractOcrProvider implements Providers.OcrProvider {

    private final String binary;
    private final long timeoutSeconds;

    public TesseractOcrProvider(String binary, long timeoutSeconds) { this.binary = binary; this.timeoutSeconds = timeoutSeconds; }

    @Override public String name() { return "tesseract"; }

    @Override public boolean available() {
        try {
            Process p = new ProcessBuilder(binary, "--version").redirectErrorStream(true).start();
            boolean done = p.waitFor(5, TimeUnit.SECONDS);
            if (!done) { p.destroyForcibly(); return false; }
            return p.exitValue() == 0;
        } catch (Exception e) { return false; }
    }

    @Override
    public Providers.OcrResult recognize(byte[] image, String languageHint) throws Exception {
        Path dir = Files.createTempDirectory("ocr-");
        try {
            Path in = dir.resolve("in.img");
            Files.write(in, image);
            List<String> cmd = new ArrayList<>(List.of(binary, in.toString(), "stdout"));
            if (languageHint != null && languageHint.matches("[a-z_+]{2,20}")) { cmd.add("-l"); cmd.add(languageHint); }
            cmd.addAll(List.of("--psm", "6", "tsv"));
            Process p = new ProcessBuilder(cmd).redirectErrorStream(false).start();
            StringBuilder out = new StringBuilder();
            try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = r.readLine()) != null) out.append(line).append('\n');
            }
            if (!p.waitFor(timeoutSeconds, TimeUnit.SECONDS)) { p.destroyForcibly(); throw new IllegalStateException("tesseract timed out"); }
            return parse(out.toString());
        } finally {
            try (var s = Files.walk(dir)) { s.sorted(java.util.Comparator.reverseOrder()).forEach(f -> f.toFile().delete()); } catch (Exception ignored) { }
        }
    }

    /** TSV columns: level page block par line word left top width height conf text. Words are conf ≥ 0 rows with text. */
    static Providers.OcrResult parse(String tsv) {
        StringBuilder text = new StringBuilder();
        double sum = 0;
        int n = 0;
        int lastLine = -1;
        for (String row : tsv.split("\n")) {
            String[] c = row.split("\t", -1);
            if (c.length < 12 || "level".equals(c[0])) continue;
            double conf;
            try { conf = Double.parseDouble(c[10]); } catch (NumberFormatException e) { continue; }
            String word = c[11].strip();
            if (conf < 0 || word.isEmpty()) continue;
            int line = Integer.parseInt(c[4]) * 1000 + Integer.parseInt(c[2]) * 100 + Integer.parseInt(c[3]);
            if (lastLine != -1 && line != lastLine) text.append('\n'); else if (text.length() > 0) text.append(' ');
            lastLine = line;
            text.append(word);
            sum += conf; n++;
        }
        return new Providers.OcrResult(text.toString().strip(), n == 0 ? 0 : sum / n);
    }
}
