package ak.dev.nibras.app.media.video;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Set;

/**
 * Watches a multipart body <b>as it streams past</b> and answers one question: how many bytes of a VIDEO part have arrived
 * so far? It never consumes or alters the body — it only observes the chunks handed to it — so the servlet container's own
 * parser still does the real parsing.
 *
 * <p>A part is a video when its own headers say so: {@code Content-Type: video/*}, or a {@code filename} with a video
 * extension. That is the "declared content-type / extension" of the upload, and it is only visible inside the body, which is
 * why the check lives at stream level rather than in a header filter. Counting is per part (from the end of the part's
 * headers to the next delimiter), never per request, so a post with a 25 MB video and six photos is not mistaken for an
 * oversize video.</p>
 *
 * <p>Cost: one pass over the bytes, a first-byte scan for the delimiter, no allocation per byte; only the small header
 * blocks are turned into strings.</p>
 */
public final class MultipartSniffer {

    static final Set<String> VIDEO_EXT = Set.of("mp4", "m4v", "mov", "webm", "mkv", "avi", "3gp", "3g2", "mpg", "mpeg", "wmv",
            "flv", "ogv", "mts", "m2ts", "qt");
    private static final int MAX_HEADER_BYTES = 8192;
    private static final byte[] CRLFCRLF = {'\r', '\n', '\r', '\n'};

    private final byte[] delimiter;        // "--" + boundary
    private byte[] carry = new byte[0];
    private long carryStartAbs = 0;        // absolute offset of carry[0]
    private long readAbs = 0;              // total bytes observed
    private long processedUpTo = 0;        // delimiters at/after this absolute offset have not been handled yet

    private boolean inVideoPart = false;
    private long videoPartStartAbs = 0;
    private long videoPartBytes = 0;       // final size of the last CLOSED video part
    private long largestClosedVideoPart = 0;
    private boolean videoSeen = false;

    public MultipartSniffer(String boundary) {
        this.delimiter = ("--" + boundary).getBytes(StandardCharsets.ISO_8859_1);
    }

    /** {@code multipart/form-data; boundary=xyz} (quoted or not) → {@code xyz}; null when absent. */
    public static String boundaryOf(String contentType) {
        if (contentType == null) return null;
        int i = contentType.toLowerCase(Locale.ROOT).indexOf("boundary=");
        if (i < 0) return null;
        String b = contentType.substring(i + 9).trim();
        if (b.startsWith("\"")) { int e = b.indexOf('"', 1); return e > 0 ? b.substring(1, e) : null; }
        int semi = b.indexOf(';');
        return (semi >= 0 ? b.substring(0, semi) : b).trim();
    }

    /** Observes the readable region of {@code chunk} (its position is not changed). */
    public void feed(ByteBuffer chunk) {
        ByteBuffer d = chunk.duplicate();
        int n = d.remaining();
        if (n <= 0) return;
        byte[] data = new byte[carry.length + n];
        System.arraycopy(carry, 0, data, 0, carry.length);
        d.get(data, carry.length, n);
        readAbs += n;
        scan(data);
    }

    /** Byte-array form (tests, other callers). */
    public void feed(byte[] bytes, int off, int len) { feed(ByteBuffer.wrap(bytes, off, len)); }

    private void scan(byte[] data) {
        int from = 0;
        int keepFrom = data.length;                       // what to carry over to the next chunk
        while (true) {
            int idx = indexOf(data, delimiter, from);
            if (idx < 0) break;
            long abs = carryStartAbs + idx;
            if (abs < processedUpTo) { from = idx + 1; continue; }          // already handled when it sat in the carry
            int hdrStart = idx + delimiter.length;
            if (hdrStart + 2 > data.length) { keepFrom = idx; break; }       // not even the CRLF / "--" yet
            if (data[hdrStart] == '-' && data[hdrStart + 1] == '-') {        // closing delimiter: the last part ends here
                closePart(abs);
                processedUpTo = abs + delimiter.length;
                from = hdrStart + 2;
                continue;
            }
            int hdrEnd = indexOf(data, CRLFCRLF, hdrStart);
            if (hdrEnd < 0) {
                if (data.length - hdrStart < MAX_HEADER_BYTES) { keepFrom = idx; break; }   // headers not complete yet
                processedUpTo = abs + delimiter.length;                                      // absurd headers: skip this one
                from = hdrStart;
                continue;
            }
            closePart(abs);                                                   // the previous part ended at this delimiter
            String headers = new String(data, hdrStart, hdrEnd - hdrStart, StandardCharsets.ISO_8859_1);
            if (isVideoPart(headers)) {
                inVideoPart = true;
                videoSeen = true;
                videoPartStartAbs = carryStartAbs + hdrEnd + CRLFCRLF.length;
            }
            processedUpTo = abs + delimiter.length;
            from = hdrEnd + CRLFCRLF.length;
        }
        // keep enough tail to see a delimiter split across two chunks
        int tail = Math.max(0, data.length - (delimiter.length + 4));
        int start = Math.min(keepFrom, tail);
        carry = new byte[data.length - start];
        System.arraycopy(data, start, carry, 0, carry.length);
        carryStartAbs += start;
    }

    private void closePart(long delimiterAbs) {
        if (!inVideoPart) return;
        videoPartBytes = Math.max(0, delimiterAbs - videoPartStartAbs - 2);      // minus the CRLF that precedes the delimiter
        largestClosedVideoPart = Math.max(largestClosedVideoPart, videoPartBytes);
        inVideoPart = false;
    }

    /** Bytes of the video part currently streaming (0 when none), or the largest closed one — whichever is larger. */
    public long largestVideoPartBytes() {
        long open = inVideoPart ? Math.max(0, readAbs - videoPartStartAbs) : 0;
        return Math.max(open, largestClosedVideoPart);
    }

    public boolean videoSeen() { return videoSeen; }

    static boolean isVideoPart(String headers) {
        for (String line : headers.split("\r\n")) {
            String l = line.toLowerCase(Locale.ROOT);
            if (l.startsWith("content-type:")) {
                String v = l.substring(13).trim();
                int semi = v.indexOf(';');
                if ((semi >= 0 ? v.substring(0, semi) : v).trim().startsWith("video/")) return true;
            } else if (l.startsWith("content-disposition:")) {
                String ext = extensionOf(line);
                if (ext != null && VIDEO_EXT.contains(ext)) return true;
            }
        }
        return false;
    }

    private static String extensionOf(String disposition) {
        String l = disposition.toLowerCase(Locale.ROOT);
        int i = l.indexOf("filename=");
        if (i < 0) i = l.indexOf("filename*=");
        if (i < 0) return null;
        int eq = l.indexOf('=', i);
        String v = disposition.substring(eq + 1).trim();
        if (v.startsWith("\"")) { int e = v.indexOf('"', 1); v = e > 0 ? v.substring(1, e) : v.substring(1); }
        else { int semi = v.indexOf(';'); if (semi >= 0) v = v.substring(0, semi); }
        int dot = v.lastIndexOf('.');
        return dot < 0 ? null : v.substring(dot + 1).trim().toLowerCase(Locale.ROOT);
    }

    private static int indexOf(byte[] hay, byte[] needle, int from) {
        byte first = needle[0];
        int max = hay.length - needle.length;
        outer:
        for (int i = from; i <= max; i++) {
            if (hay[i] != first) continue;
            for (int j = 1; j < needle.length; j++) if (hay[i + j] != needle[j]) continue outer;
            return i;
        }
        return -1;
    }
}
