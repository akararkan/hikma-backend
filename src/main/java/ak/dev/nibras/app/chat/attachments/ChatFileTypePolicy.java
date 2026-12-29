package ak.dev.nibras.app.chat.attachments;

import ak.dev.nibras.app.media.service.FileSignatureInspector;
import ak.dev.nibras.app.media.service.FileSignatureInspector.Family;

import java.util.Locale;
import java.util.Set;

/**
 * The allow/block decision for one attachment, made from the BYTES first and the name second (spec §4.3).
 * Pure: it only needs the leading bytes, the sanitized extension and the kind the sender claimed.
 *
 * <p>Rules, in order: executable code → refused whatever the name says; blocklisted extension → refused;
 * the content family must match the claimed kind and the extension; SVG / HTML / XML are allowed only as
 * {@code FILE} and are flagged download-only; unknown binary content is refused.</p>
 */
public final class ChatFileTypePolicy {

    private ChatFileTypePolicy() {}

    public static final String BLOCKED_EXECUTABLE = "FILE_EXECUTABLE";
    public static final String BLOCKED_TYPE       = "FILE_TYPE_BLOCKED";
    public static final String CONTENT_MISMATCH   = "FILE_CONTENT_MISMATCH";
    public static final String UNSUPPORTED        = "FILE_TYPE_UNSUPPORTED";
    public static final String EMPTY              = "FILE_EMPTY";

    public record Decision(boolean allowed, String code, String family, String detected,
                           boolean downloadOnly, boolean isArchive) {
        static Decision ok(String family, String detected, boolean downloadOnly, boolean archive) {
            return new Decision(true, null, family, detected, downloadOnly, archive);
        }
        static Decision no(String code, String family, String detected) {
            return new Decision(false, code, family, detected, true, false);
        }
    }

    /** Spec §4.3 blocklist plus the obvious siblings. */
    public static final Set<String> BLOCKED_EXTENSIONS = Set.of(
            "exe", "msi", "msp", "bat", "cmd", "com", "scr", "pif", "ps1", "psm1", "vbs", "vbe", "wsf", "wsh", "hta",
            "js", "jse", "mjs", "jar", "apk", "aab", "ipa", "dmg", "pkg", "sh", "bash", "zsh", "csh", "lnk", "cpl",
            "reg", "dll", "sys", "appx", "msix", "deb", "rpm", "app", "command", "gadget", "inf", "scf", "url", "iso");

    private static final Set<String> IMAGE_EXT = Set.of("jpg", "jpeg", "png", "gif", "webp", "bmp", "tif", "tiff", "heic", "heif", "avif");
    private static final Set<String> VIDEO_EXT = Set.of("mp4", "mov", "m4v", "webm", "mkv", "avi", "3gp", "3g2");
    private static final Set<String> AUDIO_EXT = Set.of("m4a", "mp3", "aac", "ogg", "oga", "opus", "flac", "wav", "amr", "weba", "caf", "mp4", "3gp", "webm");
    private static final Set<String> PDF_EXT = Set.of("pdf");
    private static final Set<String> OOXML_EXT = Set.of("docx", "xlsx", "pptx", "docm", "xlsm", "pptm", "odt", "ods", "odp", "epub", "pages", "numbers", "key");
    private static final Set<String> OLE_EXT = Set.of("doc", "xls", "ppt", "dot", "xlt", "pot", "vsd", "pub");
    private static final Set<String> ZIP_EXT = Set.of("zip", "cbz");
    private static final Set<String> OTHER_ARCHIVE_EXT = Set.of("gz", "tgz", "7z", "rar", "tar");
    private static final Set<String> TEXT_EXT = Set.of("txt", "csv", "tsv", "json", "md", "rtf", "log", "yaml", "yml", "ini", "srt", "vtt", "tex", "bib");
    /** Text-like formats a browser would RENDER — allowed, but only ever as a download (§4.3). */
    private static final Set<String> RENDERABLE_TEXT_EXT = Set.of("html", "htm", "xhtml", "svg", "svgz", "xml", "xsl");

    public static Decision decide(AttachmentKind kind, String extension, byte[] header, FileSignatureInspector inspector) {
        String ext = extension == null ? "" : extension.toLowerCase(Locale.ROOT);
        if (header == null || header.length == 0) return Decision.no(EMPTY, null, null);

        // AMR voice notes start with "#!AMR" — which the shebang check would call a script.
        if (startsWith(header, "#!AMR")) {
            return (kind == AttachmentKind.VOICE || kind == AttachmentKind.AUDIO_FILE || kind == AttachmentKind.FILE)
                    && (ext.equals("amr") || ext.isEmpty())
                    ? Decision.ok("AUDIO", "amr", kind.downloadOnly(), false)
                    : Decision.no(CONTENT_MISMATCH, "AUDIO", "amr");
        }

        FileSignatureInspector.Sniff sniff = inspector.inspect(java.util.Arrays.copyOf(header, Math.min(header.length, FileSignatureInspector.HEADER_LEN)));
        if (sniff.executable()) return Decision.no(BLOCKED_EXECUTABLE, "EXECUTABLE", sniff.detected());
        if (BLOCKED_EXTENSIONS.contains(ext)) return Decision.no(BLOCKED_TYPE, sniff.family().name(), sniff.detected());

        Family fam = sniff.family();
        String detected = sniff.detected();

        // Text-like content has no magic number: decide by extension + "looks like text".
        if (fam == Family.UNKNOWN) {
            boolean textLike = looksLikeText(header);
            if (textLike && RENDERABLE_TEXT_EXT.contains(ext)) {
                return kind == AttachmentKind.FILE ? Decision.ok("TEXT", ext, true, false)
                                                   : Decision.no(CONTENT_MISMATCH, "TEXT", ext);
            }
            if (textLike && (TEXT_EXT.contains(ext) || ext.isEmpty()) && kind == AttachmentKind.FILE) {
                return Decision.ok("TEXT", ext.isEmpty() ? "text" : ext, true, false);
            }
            return Decision.no(textLike ? CONTENT_MISMATCH : UNSUPPORTED, "UNKNOWN", null);
        }

        // From here the bytes have a known family: it must agree with the kind AND the extension.
        return switch (kind) {
            case IMAGE -> fam == Family.IMAGE && (ext.isEmpty() || IMAGE_EXT.contains(ext))
                    ? Decision.ok("IMAGE", detected, false, false) : mismatch(fam, detected);
            case VIDEO -> fam == Family.VIDEO && (ext.isEmpty() || VIDEO_EXT.contains(ext))
                    ? Decision.ok("VIDEO", detected, false, false) : mismatch(fam, detected);
            case VOICE, AUDIO_FILE -> audioLike(fam, detected, ext, kind);
            case FILE -> fileFamily(fam, detected, ext);
        };
    }

    private static Decision audioLike(Family fam, String detected, String ext, AttachmentKind kind) {
        // Phone and browser recorders emit MP4/3GP-in-ISO and WebM containers: ffprobe confirms "audio only" later.
        boolean containerAudio = fam == Family.VIDEO && kind == AttachmentKind.VOICE
                && (ext.isEmpty() || Set.of("mp4", "m4a", "3gp", "3g2", "webm", "weba", "caf", "mkv").contains(ext));
        if ((fam == Family.AUDIO && (ext.isEmpty() || AUDIO_EXT.contains(ext))) || containerAudio) {
            return Decision.ok("AUDIO", detected, false, false);
        }
        return mismatch(fam, detected);
    }

    private static Decision fileFamily(Family fam, String detected, String ext) {
        switch (fam) {
            case PDF:
                return PDF_EXT.contains(ext) || ext.isEmpty() ? Decision.ok("PDF", detected, true, false) : mismatch(fam, detected);
            case ARCHIVE:
                if (detected != null && detected.equals("zip")) {
                    if (OOXML_EXT.contains(ext)) return Decision.ok("DOCUMENT", "ooxml", true, true);
                    if (ZIP_EXT.contains(ext) || ext.isEmpty()) return Decision.ok("ARCHIVE", "zip", true, true);
                    return mismatch(fam, detected);
                }
                if ("ole2".equals(detected)) return OLE_EXT.contains(ext) ? Decision.ok("DOCUMENT", "ole2", true, false) : mismatch(fam, detected);
                return OTHER_ARCHIVE_EXT.contains(ext) ? Decision.ok("ARCHIVE", detected, true, "gzip".equals(detected)) : mismatch(fam, detected);
            case IMAGE:
                return IMAGE_EXT.contains(ext) || ext.isEmpty() ? Decision.ok("IMAGE", detected, true, false) : mismatch(fam, detected);
            case VIDEO:
                return VIDEO_EXT.contains(ext) || ext.isEmpty() ? Decision.ok("VIDEO", detected, true, false) : mismatch(fam, detected);
            case AUDIO:
                return AUDIO_EXT.contains(ext) || ext.isEmpty() ? Decision.ok("AUDIO", detected, true, false) : mismatch(fam, detected);
            default:
                return Decision.no(UNSUPPORTED, fam.name(), detected);
        }
    }

    private static Decision mismatch(Family fam, String detected) {
        return Decision.no(CONTENT_MISMATCH, fam.name(), detected);
    }

    private static boolean startsWith(byte[] h, String prefix) {
        if (h.length < prefix.length()) return false;
        for (int i = 0; i < prefix.length(); i++) if (h[i] != (byte) prefix.charAt(i)) return false;
        return true;
    }

    /** No NUL bytes and under 5 % control characters in the sampled header (UTF-8 multi-byte text passes). */
    static boolean looksLikeText(byte[] h) {
        int n = Math.min(h.length, 4096);
        int control = 0;
        for (int i = 0; i < n; i++) {
            int b = h[i] & 0xFF;
            if (b == 0) return false;
            if (b < 0x09 || (b > 0x0D && b < 0x20)) control++;
        }
        return control * 20 <= n;
    }
}
