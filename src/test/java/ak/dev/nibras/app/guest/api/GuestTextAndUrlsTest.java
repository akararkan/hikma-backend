package ak.dev.nibras.app.guest.api;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class GuestTextAndUrlsTest {

    @Test
    void lineRemovesControlAndBidiTricksAndCollapsesSpaces() {
        assertThat(GuestText.line("  Ali \u202E evil\u0000 \n name  ", 100)).isEqualTo("Ali evil name");
        assertThat(GuestText.line(null, 10)).isNull();
        assertThat(GuestText.line("abcdefghij", 4)).hasSizeLessThanOrEqualTo(5);
    }

    @Test
    void bodyKeepsLineBreaksButNotControlCharacters() {
        assertThat(GuestText.body("one\r\ntwo\u0007\nthree", 100)).isEqualTo("one\ntwo \nthree");
    }

    @Test
    void urlsAreProxyPathsOrHttpsOnly() {
        assertThat(GuestUrls.publicUrl("/api/v1/media/media/abc/avatar_512.jpg", null)).isEqualTo("/api/v1/media/media/abc/avatar_512.jpg");
        assertThat(GuestUrls.publicUrl("/api/v1/media/media/abc/a.jpg", "https://cdn.example.org/")).isEqualTo("https://cdn.example.org/api/v1/media/media/abc/a.jpg");
        assertThat(GuestUrls.publicUrl("https://cdn.example.org/a.jpg", null)).isEqualTo("https://cdn.example.org/a.jpg");
        for (String bad : new String[]{"http://x/a.jpg", "javascript:alert(1)", "data:text/html;base64,AAA", "//x/a.jpg", "/etc/passwd", "/api/v1/media/../../x y", "file:///x", "", "  "}) {
            assertThat(GuestUrls.publicUrl(bad, null)).as(bad).isNull();
        }
        assertThat(GuestUrls.publicUrl(null, null)).isNull();
    }
}
