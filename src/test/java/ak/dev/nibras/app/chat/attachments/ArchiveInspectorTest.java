package ak.dev.nibras.app.chat.attachments;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.zip.GZIPOutputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.assertj.core.api.Assertions.assertThat;

class ArchiveInspectorTest {

    private static ChatMediaProperties.Archive limits() {
        ChatMediaProperties.Archive a = new ChatMediaProperties.Archive();
        a.setMaxEntries(50);
        a.setMaxNestingDepth(1);
        a.setMaxUncompressedBytes(8L * 1024 * 1024);
        a.setMaxEntryRatio(100);
        a.setRatioFloorBytes(256 * 1024);
        return a;
    }

    private static byte[] zip(Object... nameAndData) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        try (ZipOutputStream z = new ZipOutputStream(bos)) {
            for (int i = 0; i < nameAndData.length; i += 2) {
                z.putNextEntry(new ZipEntry((String) nameAndData[i]));
                z.write((byte[]) nameAndData[i + 1]);
                z.closeEntry();
            }
        }
        return bos.toByteArray();
    }

    private static String inspect(byte[] zip) { return ArchiveInspector.inspectZip(new ByteArrayInputStream(zip), limits()); }

    @Test void aNormalArchivePasses() throws Exception {
        assertThat(inspect(zip("a.txt", "hello".getBytes(), "dir/b.txt", "world".getBytes()))).isNull();
    }

    @Test void tooManyEntriesIsRefused() throws Exception {
        Object[] args = new Object[120];
        for (int i = 0; i < 60; i++) { args[2 * i] = "f" + i + ".txt"; args[2 * i + 1] = new byte[] {1}; }
        assertThat(inspect(zip(args))).isEqualTo(ArchiveInspector.TOO_MANY_ENTRIES);
    }

    @Test void aClassicBombOfZerosIsCaughtByTheBytesItActuallyProduces() throws Exception {
        byte[] zeros = new byte[40 * 1024 * 1024];                      // 40 MB of zeros compresses to ~40 KB
        byte[] z = zip("bomb.bin", zeros);
        assertThat(z.length).isLessThan(200 * 1024);
        assertThat(inspect(z)).isIn(ArchiveInspector.TOO_LARGE, ArchiveInspector.BOMB);
    }

    @Test void aHighRatioEntryUnderTheTotalCapIsStillABomb() throws Exception {
        byte[] zeros = new byte[6 * 1024 * 1024];                       // under the 8 MB total cap, ratio ≈ 1000
        assertThat(inspect(zip("squeezed.bin", zeros))).isEqualTo(ArchiveInspector.BOMB);
    }

    @Test void nestedArchivesBeyondTheDepthLimitAreRefused() throws Exception {
        byte[] inner = zip("x.txt", "x".getBytes());
        byte[] middle = zip("inner.zip", inner);
        byte[] outer = zip("middle.zip", middle);                        // depth 2 > limit 1
        assertThat(inspect(outer)).isEqualTo(ArchiveInspector.TOO_DEEP);
        assertThat(inspect(middle)).isNull();                            // depth 1 is fine
    }

    @Test void zipSlipStylePathsAreRefusedEvenThoughNothingIsExtracted() throws Exception {
        assertThat(inspect(zip("../../evil.sh", "x".getBytes()))).isEqualTo(ArchiveInspector.PATH_TRICK);
        assertThat(inspect(zip("/etc/passwd", "x".getBytes()))).isEqualTo(ArchiveInspector.PATH_TRICK);
    }

    @Test void garbageIsCorruptNotAnException() {
        assertThat(inspect(new byte[] {'P', 'K', 3, 4, 1, 2, 3, 4, 5, 6, 7, 8, 9})).isEqualTo(ArchiveInspector.CORRUPT);
    }

    @Test void gzipBombsAreCountedToo() throws Exception {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        try (GZIPOutputStream g = new GZIPOutputStream(bos)) { g.write(new byte[30 * 1024 * 1024]); }
        assertThat(ArchiveInspector.inspectGzip(new ByteArrayInputStream(bos.toByteArray()), limits())).isEqualTo(ArchiveInspector.TOO_LARGE);
        ByteArrayOutputStream ok = new ByteArrayOutputStream();
        try (GZIPOutputStream g = new GZIPOutputStream(ok)) { g.write("small".getBytes()); }
        assertThat(ArchiveInspector.inspectGzip(new ByteArrayInputStream(ok.toByteArray()), limits())).isNull();
    }
}
