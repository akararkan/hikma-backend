package ak.dev.nibras.app.chat.attachments;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.assertj.core.api.Assertions.assertThat;

class FileNameSanitizerTest {

    private static FileNameSanitizer.Result s(String raw) { return FileNameSanitizer.sanitize(raw, 120); }

    @Test
    void rightToLeftOverrideCannotDisguiseAnExtension() {
        // "invoice" + RLO + "fdp.exe" renders as "invoiceexe.pdf" — the real extension is exe
        FileNameSanitizer.Result r = s("invoice\u202Efdp.exe");
        assertThat(r.displayName()).isEqualTo("invoicefdp.exe");
        assertThat(r.extension()).isEqualTo("exe");
        assertThat(r.changed()).isTrue();
    }

    @ParameterizedTest
    @CsvSource({"U+202A", "U+202B", "U+202C", "U+202D", "U+202E", "U+2066", "U+2067", "U+2068", "U+2069", "U+200E", "U+200F", "U+061C", "U+200B", "U+FEFF"})
    void everyHiddenDirectionOrFormatCharacterIsRemoved(String cp) {
        String ch = new String(Character.toChars(Integer.parseInt(cp.substring(2), 16)));
        assertThat(s("re" + ch + "port.pdf").displayName()).isEqualTo("report.pdf");
    }

    @Test
    void zeroWidthNonJoinerSurvivesBecausePersianAndKurdishSpellingNeedsIt() {
        assertThat(s("می\u200Cخواهم.txt").displayName()).contains("\u200C");
    }

    @Test
    void pathSeparatorsAndTraversalNeverSurvive() {
        assertThat(s("../../etc/passwd").displayName()).doesNotContain("/").doesNotContain("..");
        assertThat(s("C:\\Windows\\system32\\evil.dll").displayName()).doesNotContain("\\").doesNotContain(":");
        assertThat(s("a/b\\c.txt").displayName()).isEqualTo("a_b_c.txt");
    }

    @Test
    void controlCharactersAndNulAreDropped() {
        assertThat(s("na\u0000me\u0007\u001F.txt").displayName()).isEqualTo("name.txt");
        assertThat(s("line1\nline2.txt").displayName()).isEqualTo("line1 line2.txt");
    }

    @Test
    void leadingAndTrailingDotsAndSpacesAreStrippedAndWindowsDeviceNamesDefused() {
        assertThat(s("  ..hidden. ").displayName()).isEqualTo("hidden");
        assertThat(s("CON.txt").displayName()).isEqualTo("_CON.txt");
        assertThat(s("nul").displayName()).isEqualTo("_nul");
        assertThat(s("LPT1.pdf").displayName()).isEqualTo("_LPT1.pdf");
    }

    @Test
    void emptyOrNullBecomesAFallbackName() {
        assertThat(s(null).displayName()).isEqualTo("file");
        assertThat(s("").displayName()).isEqualTo("file");
        assertThat(s("...").displayName()).isEqualTo("file");
        assertThat(s("\u202E\u202D").displayName()).isEqualTo("file");
    }

    @Test
    void longNamesAreCutInCodePointsButTheExtensionStaysVisible() {
        String longName = "a".repeat(300) + ".pdf";
        FileNameSanitizer.Result r = s(longName);
        assertThat(r.displayName().codePointCount(0, r.displayName().length())).isLessThanOrEqualTo(120);
        assertThat(r.displayName()).endsWith(".pdf");
        assertThat(r.extension()).isEqualTo("pdf");
    }

    @Test
    void arabicAndKurdishNamesKeepTheirLettersAndAreNotCutMidCharacter() {
        String kurdish = "ڕاپۆرتی ساڵانە ۲۰۲۶.pdf";
        assertThat(s(kurdish).displayName()).isEqualTo(kurdish);
        String emoji = "😀".repeat(200) + ".png";                          // surrogate pairs must not be split
        String cut = s(emoji).displayName();
        assertThat(cut).endsWith(".png");
        assertThat(cut.chars().filter(c -> Character.isLowSurrogate((char) c)).count()).isEqualTo(cut.chars().filter(c -> Character.isHighSurrogate((char) c)).count());
    }

    @Test
    void aNameThatIsOnlyAnExtensionHasNoExtension() {
        FileNameSanitizer.Result r = s(".bashrc");
        assertThat(r.extension()).isEmpty();
    }

    @Test
    void doubleExtensionsExposeTheRealOne() {
        assertThat(s("holiday.jpg.exe").extension()).isEqualTo("exe");
        assertThat(s("archive.tar.gz").extension()).isEqualTo("gz");
    }
}
