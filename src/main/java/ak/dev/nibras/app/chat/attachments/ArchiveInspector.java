package ak.dev.nibras.app.chat.attachments;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.zip.GZIPInputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * Zip-bomb resistance (spec §4.3: "scan with limits (size, depth, entry count); never extract on the server").
 * The archive is READ, never written anywhere: the point is to count what it would expand to. The limits are
 * measured on the bytes actually produced while reading — a bomb that lies in its headers is still caught.
 */
public final class ArchiveInspector {

    private ArchiveInspector() {}

    public static final String TOO_MANY_ENTRIES = "ARCHIVE_TOO_MANY_ENTRIES";
    public static final String TOO_LARGE        = "ARCHIVE_TOO_LARGE_UNCOMPRESSED";
    public static final String TOO_DEEP         = "ARCHIVE_TOO_DEEP";
    public static final String BOMB             = "ARCHIVE_EXPANSION_RATIO";
    public static final String PATH_TRICK       = "ARCHIVE_PATH_TRICK";
    public static final String CORRUPT          = "ARCHIVE_CORRUPT";

    /** @return null when the archive is within limits; otherwise the reason code. */
    public static String inspectZip(Path file, ChatMediaProperties.Archive limits) {
        try (InputStream in = new BufferedInputStream(Files.newInputStream(file))) {
            return inspectZip(in, limits);
        } catch (IOException e) {
            return CORRUPT;
        }
    }

    public static String inspectZip(InputStream in, ChatMediaProperties.Archive limits) {
        Budget budget = new Budget(limits);
        try {
            BufferedInputStream buffered = in instanceof BufferedInputStream b ? b : new BufferedInputStream(in);
            buffered.mark(8);
            byte[] head = buffered.readNBytes(4);
            buffered.reset();
            String verdict = walk(new ZipInputStream(buffered), 0, limits, budget);
            // A "PK…" file that yields no entry at all is only legitimate as an EMPTY archive (end-of-central-directory first).
            if (verdict == null && budget.entries == 0 && !(head.length == 4 && head[2] == 5 && head[3] == 6)) return CORRUPT;
            return verdict;
        } catch (IOException | RuntimeException e) {
            return CORRUPT;
        }
    }

    /** gzip: count what it expands to, bounded; the result of a bomb is a refusal, not an exception. */
    public static String inspectGzip(InputStream in, ChatMediaProperties.Archive limits) {
        try (GZIPInputStream gz = new GZIPInputStream(in)) {
            long total = 0;
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = gz.read(buf)) > 0) {
                total += n;
                if (total > limits.getMaxUncompressedBytes()) return TOO_LARGE;
            }
            return null;
        } catch (IOException e) {
            return CORRUPT;
        }
    }

    private static final class Budget {
        long bytes;
        int entries;
        final long maxBytes;
        final int maxEntries;
        Budget(ChatMediaProperties.Archive l) { maxBytes = l.getMaxUncompressedBytes(); maxEntries = l.getMaxEntries(); }
    }

    private static String walk(ZipInputStream zin, int depth, ChatMediaProperties.Archive limits, Budget budget) throws IOException {
        ZipEntry e;
        byte[] buf = new byte[64 * 1024];
        while ((e = zin.getNextEntry()) != null) {
            if (++budget.entries > budget.maxEntries) return TOO_MANY_ENTRIES;
            String name = e.getName();
            if (name.startsWith("/") || name.contains("../") || name.contains("..\\") || name.indexOf('\0') >= 0) return PATH_TRICK;
            if (e.isDirectory()) continue;

            boolean nested = isArchiveName(name);
            if (nested && depth + 1 > limits.getMaxNestingDepth()) return TOO_DEEP;

            long produced = 0;
            java.io.ByteArrayOutputStream keep = nested ? new java.io.ByteArrayOutputStream() : null;
            int n;
            while ((n = zin.read(buf)) > 0) {
                produced += n;
                budget.bytes += n;
                if (budget.bytes > budget.maxBytes) return TOO_LARGE;
                if (keep != null) {
                    if (keep.size() + n > budget.maxBytes) return TOO_LARGE;
                    keep.write(buf, 0, n);
                }
            }
            long compressed = e.getCompressedSize();           // -1 for streamed entries: the byte budget still protects
            if (compressed > 0 && produced > limits.getRatioFloorBytes() && produced / compressed > limits.getMaxEntryRatio()) return BOMB;
            if (keep != null && keep.size() > 4 && keep.toByteArray()[0] == 'P') {
                String inner = walk(new ZipInputStream(new java.io.ByteArrayInputStream(keep.toByteArray())), depth + 1, limits, budget);
                if (inner != null) return inner;
            }
        }
        return null;
    }

    private static boolean isArchiveName(String name) {
        String n = name.toLowerCase(Locale.ROOT);
        return n.endsWith(".zip") || n.endsWith(".jar") || n.endsWith(".apk") || n.endsWith(".docx") || n.endsWith(".xlsx") || n.endsWith(".pptx");
    }
}
