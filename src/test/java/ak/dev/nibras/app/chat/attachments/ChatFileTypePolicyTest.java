package ak.dev.nibras.app.chat.attachments;

import ak.dev.nibras.app.media.service.FileSignatureInspector;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;

import static ak.dev.nibras.app.chat.attachments.AttachmentKind.*;
import static org.assertj.core.api.Assertions.assertThat;

class ChatFileTypePolicyTest {

    private final FileSignatureInspector inspector = new FileSignatureInspector();

    private static byte[] bytes(int... b) { byte[] o = new byte[Math.max(64, b.length)]; for (int i = 0; i < b.length; i++) o[i] = (byte) b[i]; return o; }
    private static byte[] ascii(String s) { return s.getBytes(StandardCharsets.UTF_8); }

    private static final byte[] JPEG = bytes(0xFF, 0xD8, 0xFF, 0xE0, 0, 0x10, 'J', 'F', 'I', 'F');
    private static final byte[] PNG = bytes(0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A);
    private static final byte[] PDF = ascii("%PDF-1.7\n%âãÏÓ\n1 0 obj");
    private static final byte[] ZIP = bytes('P', 'K', 3, 4, 20, 0);
    private static final byte[] MZ = bytes('M', 'Z', 0x90, 0, 3, 0);
    private static final byte[] M4A = bytes(0, 0, 0, 0x20, 'f', 't', 'y', 'p', 'M', '4', 'A', ' ');
    private static final byte[] MP4 = bytes(0, 0, 0, 0x20, 'f', 't', 'y', 'p', 'i', 's', 'o', 'm');
    private static final byte[] WEBM = bytes(0x1A, 0x45, 0xDF, 0xA3, 0x9F, 0x42);
    private static final byte[] OLE = bytes(0xD0, 0xCF, 0x11, 0xE0, 0xA1, 0xB1);

    private ChatFileTypePolicy.Decision d(AttachmentKind k, String ext, byte[] header) {
        return ChatFileTypePolicy.decide(k, ext, header, inspector);
    }

    @Test void anExecutableIsRefusedWhateverItIsCalled() {
        for (String ext : new String[] {"jpg", "pdf", "exe", "txt", ""}) {
            ChatFileTypePolicy.Decision x = d(FILE, ext, MZ);
            assertThat(x.allowed()).as(ext).isFalse();
            assertThat(x.code()).isEqualTo(ChatFileTypePolicy.BLOCKED_EXECUTABLE);
        }
        assertThat(d(IMAGE, "jpg", MZ).allowed()).isFalse();
    }

    @Test void shellScriptsAreExecutables() {
        assertThat(d(FILE, "txt", ascii("#!/bin/sh\nrm -rf /")).code()).isEqualTo(ChatFileTypePolicy.BLOCKED_EXECUTABLE);
    }

    @Test void everySpecBlocklistedExtensionIsRefusedEvenWithHarmlessBytes() {
        for (String ext : new String[] {"exe", "msi", "bat", "cmd", "com", "scr", "ps1", "vbs", "js", "jar", "apk", "dmg", "sh", "lnk"}) {
            ChatFileTypePolicy.Decision x = d(FILE, ext, ascii("just some text here to look harmless"));
            assertThat(x.allowed()).as(ext).isFalse();
            assertThat(x.code()).isEqualTo(ChatFileTypePolicy.BLOCKED_TYPE);
        }
    }

    @Test void contentMustMatchTheClaimedKindAndExtension() {
        assertThat(d(IMAGE, "jpg", JPEG).allowed()).isTrue();
        assertThat(d(IMAGE, "png", JPEG).allowed()).isTrue();          // extension is only checked against the family
        assertThat(d(IMAGE, "jpg", PDF).code()).isEqualTo(ChatFileTypePolicy.CONTENT_MISMATCH);
        assertThat(d(IMAGE, "pdf", JPEG).code()).isEqualTo(ChatFileTypePolicy.CONTENT_MISMATCH);
        assertThat(d(FILE, "pdf", JPEG).allowed()).isFalse();           // a JPEG named .pdf is not a PDF
        assertThat(d(FILE, "pdf", PDF).allowed()).isTrue();
        assertThat(d(FILE, "docx", PDF).allowed()).isFalse();
    }

    @Test void officeFilesAreZipsAndPlainZipsAreArchives() {
        ChatFileTypePolicy.Decision docx = d(FILE, "docx", ZIP);
        assertThat(docx.allowed()).isTrue();
        assertThat(docx.family()).isEqualTo("DOCUMENT");
        assertThat(docx.isArchive()).isTrue();                          // still inspected for bombs
        assertThat(d(FILE, "zip", ZIP).family()).isEqualTo("ARCHIVE");
        assertThat(d(FILE, "pdf", ZIP).allowed()).isFalse();            // zip content, pdf name
        assertThat(d(FILE, "doc", OLE).allowed()).isTrue();
        assertThat(d(FILE, "jar", ZIP).allowed()).isFalse();            // blocklisted
    }

    @Test void svgHtmlAndXmlAreAllowedOnlyAsDownloadsAndOnlyAsFiles() {
        byte[] svg = ascii("<svg xmlns=\"http://www.w3.org/2000/svg\" onload=\"alert(1)\"></svg>");
        ChatFileTypePolicy.Decision f = d(FILE, "svg", svg);
        assertThat(f.allowed()).isTrue();
        assertThat(f.downloadOnly()).isTrue();
        assertThat(d(IMAGE, "svg", svg).allowed()).isFalse();           // never an inline image
        assertThat(d(FILE, "html", ascii("<html><script>alert(1)</script></html>")).downloadOnly()).isTrue();
        assertThat(d(IMAGE, "html", ascii("<html></html>")).allowed()).isFalse();
    }

    @Test void plainTextNeedsTextBytesAndABinaryBlobCalledTxtIsRefused() {
        assertThat(d(FILE, "txt", ascii("hello, سڵاو, merhaba")).allowed()).isTrue();
        assertThat(d(FILE, "csv", ascii("a,b\n1,2\n")).allowed()).isTrue();
        byte[] blob = new byte[200];
        for (int i = 0; i < blob.length; i++) blob[i] = (byte) (i % 7 == 0 ? 0 : 0x80 + i);
        ChatFileTypePolicy.Decision x = d(FILE, "txt", blob);
        assertThat(x.allowed()).isFalse();
    }

    @Test void voiceAcceptsPhoneAndBrowserRecordings() {
        assertThat(d(VOICE, "m4a", M4A).allowed()).isTrue();
        assertThat(d(VOICE, "mp4", MP4).allowed()).isTrue();            // ISO container: ffprobe confirms audio-only later
        assertThat(d(VOICE, "webm", WEBM).allowed()).isTrue();          // MediaRecorder
        assertThat(d(VOICE, "amr", ascii("#!AMR\n\u0000\u0000")).allowed()).isTrue();   // not a shebang script!
        assertThat(d(VOICE, "jpg", JPEG).allowed()).isFalse();
        assertThat(d(VOICE, "exe", MZ).allowed()).isFalse();
    }

    @Test void anAmrFileIsNotMistakenForAScriptButARealShebangStillIs() {
        assertThat(d(AUDIO_FILE, "amr", ascii("#!AMR-WB\n")).allowed()).isTrue();
        assertThat(d(AUDIO_FILE, "amr", ascii("#!/bin/bash\n")).allowed()).isFalse();
    }

    @Test void videoNeedsAVideoContainer() {
        assertThat(d(VIDEO, "mp4", MP4).allowed()).isTrue();
        assertThat(d(VIDEO, "webm", WEBM).allowed()).isTrue();
        assertThat(d(VIDEO, "mp4", JPEG).allowed()).isFalse();
    }

    @Test void emptyContentIsRefused() {
        assertThat(d(FILE, "pdf", new byte[0]).code()).isEqualTo(ChatFileTypePolicy.EMPTY);
        assertThat(d(FILE, "pdf", null).code()).isEqualTo(ChatFileTypePolicy.EMPTY);
    }

    @Test void mediaCanBeSentAsAFileButThenIsDownloadOnly() {
        ChatFileTypePolicy.Decision x = d(FILE, "png", PNG);
        assertThat(x.allowed()).isTrue();
        assertThat(x.downloadOnly()).isTrue();
    }
}
