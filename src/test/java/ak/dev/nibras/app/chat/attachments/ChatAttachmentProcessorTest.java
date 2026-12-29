package ak.dev.nibras.app.chat.attachments;

import ak.dev.nibras.app.chat.attachments.ChatAttachmentProcessor.Outcome;
import ak.dev.nibras.app.chat.voice.VoiceNormalizer;
import ak.dev.nibras.app.media.config.MediaProperties;
import ak.dev.nibras.app.media.event.MediaEventPublisher;
import ak.dev.nibras.app.media.service.FfmpegRunner;
import ak.dev.nibras.app.media.service.FileSignatureInspector;
import ak.dev.nibras.app.moderation.workflow.MalwareScanService;
import ak.dev.nibras.app.moderation.workflow.MalwareScanner;
import ak.dev.nibras.app.research.service.S3StorageService;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** The PROCESSING → READY | BLOCKED | FAILED pipeline with fakes for storage, the scanner and the stores. */
class ChatAttachmentProcessorTest {

    /** The standard harmless antivirus test string (EICAR). It is not malware; engines flag it by convention. */
    static final String EICAR = "X5O!P%@AP[4\\PZX54(P^)7CC)7}$EICAR-STANDARD-ANTIVIRUS-TEST-FILE!$H+H*";

    ChatAttachmentStore store = mock(ChatAttachmentStore.class);
    S3StorageService storage = mock(S3StorageService.class);
    MalwareScanService malware = mock(MalwareScanService.class);
    VoiceNormalizer voice = mock(VoiceNormalizer.class);
    MediaEventPublisher mediaEvents = mock(MediaEventPublisher.class);
    ChatAttachmentEvents events = mock(ChatAttachmentEvents.class);
    ChatMediaProperties props = new ChatMediaProperties();
    ChatAttachmentProcessor processor;

    final UUID id = UUID.randomUUID();
    final UUID owner = UUID.randomUUID();
    final UUID conv = UUID.randomUUID();
    int attempts = 0;

    @BeforeEach
    void setUp() throws IOException {
        processor = new ChatAttachmentProcessor(store, props, storage, new FileSignatureInspector(), malware, voice, mediaEvents, events, new SimpleMeterRegistry());
        when(malware.enabled()).thenReturn(true);
        when(malware.scan(any())).thenAnswer(i -> {
            String content = new String(((InputStream) i.getArgument(0)).readAllBytes(), StandardCharsets.ISO_8859_1);
            return content.contains("EICAR-STANDARD-ANTIVIRUS-TEST-FILE") ? MalwareScanner.Result.infected("Eicar-Test-Signature", "fake") : MalwareScanner.Result.clean("fake");
        });
        when(store.markReady(any(), any(), any(), anyLong(), any(), any(), any(), anyBoolean(), any())).thenReturn(true);
        when(store.markBlocked(any(), any(), any())).thenReturn(true);
        when(store.markFailed(any(), any())).thenReturn(true);
        when(store.bumpAttempts(any())).thenAnswer(i -> ++attempts);
    }

    private ChatAttachment row(AttachmentKind kind, String name, long size) {
        return new ChatAttachment(id, owner, conv, null, kind, AttachmentState.PROCESSING, name, "application/octet-stream", size, size, null,
                "uploads/chat/" + id, null, UUID.randomUUID(), null, null, null, false, null, null, null, null, null, 0, kind.downloadOnly(),
                OffsetDateTime.now(), OffsetDateTime.now(), null, null);
    }

    private void objectIs(byte[] bytes) {
        when(storage.getObject(anyString())).thenAnswer(i -> new S3StorageService.S3ObjectStream(new ByteArrayInputStream(bytes), "application/octet-stream", bytes.length));
    }

    private static byte[] pdf() { return "%PDF-1.7\n1 0 obj\n<<>>\nendobj\ntrailer\n%%EOF".getBytes(StandardCharsets.ISO_8859_1); }

    private Outcome run(ChatAttachment a) {
        when(store.find(id)).thenReturn(java.util.Optional.of(a));
        return processor.process(id);
    }

    @Test void aCleanPdfBecomesReadyAndTheSenderIsTold() {
        objectIs(pdf());
        assertThat(run(row(AttachmentKind.FILE, "report.pdf", 60))).isEqualTo(Outcome.READY);
        verify(store).markReady(eq(id), eq("uploads/chat/" + id), any(), anyLong(), matches("[0-9a-f]{64}"), any(), any(), eq(false), eq("CLEAN"));
        verify(events).ready(any());
    }

    @Test void theEicarTestFileIsBlockedAndItsObjectRemoved() {
        objectIs((EICAR + "\n").getBytes(StandardCharsets.ISO_8859_1));
        assertThat(run(row(AttachmentKind.FILE, "notes.txt", 70))).isEqualTo(Outcome.BLOCKED);
        verify(store).markBlocked(id, "FILE_INFECTED", "INFECTED");
        verify(store, never()).markReady(any(), any(), any(), anyLong(), any(), any(), any(), anyBoolean(), any());
        verify(mediaEvents).publishDeleteAsset(any());
        verify(events).updated(any());
    }

    @Test void anUnreachableScannerIsNeverTreatedAsClean() throws IOException {
        objectIs(pdf());
        doThrow(new IOException("clamd down")).when(malware).scan(any());
        assertThat(run(row(AttachmentKind.FILE, "report.pdf", 60))).isEqualTo(Outcome.RETRY);            // 1st attempt: stays PROCESSING
        assertThat(run(row(AttachmentKind.FILE, "report.pdf", 60))).isEqualTo(Outcome.RETRY);            // 2nd
        assertThat(run(row(AttachmentKind.FILE, "report.pdf", 60))).isEqualTo(Outcome.FAILED);           // 3rd = max attempts
        verify(store).markFailed(id, "SCAN_UNAVAILABLE");
        verify(store, never()).markReady(any(), any(), any(), anyLong(), any(), any(), any(), anyBoolean(), any());
    }

    @Test void withTheScannerOffAFileIsReadyAndMarkedUnscannedUnlessScanningIsRequired() {
        when(malware.enabled()).thenReturn(false);
        objectIs(pdf());
        assertThat(run(row(AttachmentKind.FILE, "a.pdf", 60))).isEqualTo(Outcome.READY);
        verify(store).markReady(eq(id), any(), any(), anyLong(), any(), any(), any(), eq(false), eq("DISABLED"));

        props.getAttachments().setRequireMalwareScan(true);
        attempts = 0;
        reset(store);
        when(store.markFailed(any(), any())).thenReturn(true);
        when(store.bumpAttempts(any())).thenAnswer(i -> ++attempts);
        assertThat(run(row(AttachmentKind.FILE, "a.pdf", 60))).isEqualTo(Outcome.RETRY);
        verify(store, never()).markReady(any(), any(), any(), anyLong(), any(), any(), any(), anyBoolean(), any());
    }

    @Test void imagesAreNotVirusScannedButStillCheckedByContent() throws IOException {
        objectIs(new byte[] {(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xE0, 0, 16, 'J', 'F', 'I', 'F', 0, 1});
        assertThat(run(row(AttachmentKind.IMAGE, "photo.jpg", 12))).isEqualTo(Outcome.READY);
        verify(malware, never()).scan(any());
        verify(store).markReady(eq(id), any(), any(), anyLong(), any(), any(), any(), eq(false), eq("SKIPPED_IMAGE"));
    }

    @Test void anExecutableDisguisedAsAPdfIsBlockedBeforeAnyScan() throws IOException {
        objectIs(new byte[] {'M', 'Z', (byte) 0x90, 0, 3, 0, 0, 0});
        assertThat(run(row(AttachmentKind.FILE, "invoice.pdf", 8))).isEqualTo(Outcome.BLOCKED);
        verify(store).markBlocked(id, ChatFileTypePolicy.BLOCKED_EXECUTABLE, null);
        verify(malware, never()).scan(any());
    }

    @Test void aJpegCalledPdfIsAContentMismatch() {
        objectIs(new byte[] {(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xE0, 0, 16, 'J', 'F', 'I', 'F', 0, 1});
        assertThat(run(row(AttachmentKind.FILE, "contract.pdf", 12))).isEqualTo(Outcome.BLOCKED);
        verify(store).markBlocked(id, ChatFileTypePolicy.CONTENT_MISMATCH, null);
    }

    @Test void aZipBombIsBlocked() throws IOException {
        props.getAttachments().getArchive().setMaxUncompressedBytes(4L * 1024 * 1024);
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        try (ZipOutputStream z = new ZipOutputStream(bos)) { z.putNextEntry(new ZipEntry("zeros.bin")); z.write(new byte[30 * 1024 * 1024]); z.closeEntry(); }
        objectIs(bos.toByteArray());
        assertThat(run(row(AttachmentKind.FILE, "photos.zip", bos.size()))).isEqualTo(Outcome.BLOCKED);
        ArgumentCaptor<String> code = ArgumentCaptor.forClass(String.class);
        verify(store).markBlocked(eq(id), code.capture(), any());
        assertThat(code.getValue()).startsWith("ARCHIVE_");
    }

    @Test void anObjectBiggerThanTheKindsLimitIsBlockedEvenIfTheDeclaredSizeLied() {
        props.getLimits().setFileMaxBytes(1000);
        objectIs(new byte[5000]);
        assertThat(run(row(AttachmentKind.FILE, "x.pdf", 10))).isEqualTo(Outcome.BLOCKED);
        verify(store).markBlocked(id, "CHAT_FILE_TOO_LARGE", null);
    }

    @Test void aMissingObjectFailsPermanently() {
        when(storage.getObject(anyString())).thenThrow(new ak.dev.nibras.app.common.exception.ResourceNotFoundException("Object", "key", "x"));
        assertThat(run(row(AttachmentKind.FILE, "x.pdf", 10))).isEqualTo(Outcome.FAILED);
        verify(store).markFailed(id, "CHAT_OBJECT_MISSING");
    }

    @Test void onlyAProcessingRowIsProcessedAndAReplayIsIgnored() {
        objectIs(pdf());
        ChatAttachment ready = new ChatAttachment(id, owner, conv, null, AttachmentKind.FILE, AttachmentState.READY, "a.pdf", null, 1L, 1, null, "k", null, null,
                null, null, null, false, null, null, null, null, null, 0, true, null, null, null, null);
        when(store.find(id)).thenReturn(java.util.Optional.of(ready));
        assertThat(processor.process(id)).isEqualTo(Outcome.SKIPPED);
        when(store.find(id)).thenReturn(java.util.Optional.empty());
        assertThat(processor.process(id)).isEqualTo(Outcome.SKIPPED);
        verify(store, never()).markReady(any(), any(), any(), anyLong(), any(), any(), any(), anyBoolean(), any());
    }

    @Test void aRaceLostOnMarkReadyIsASkipNotADoubleReady() {
        objectIs(pdf());
        when(store.markReady(any(), any(), any(), anyLong(), any(), any(), any(), anyBoolean(), any())).thenReturn(false);
        assertThat(run(row(AttachmentKind.FILE, "a.pdf", 60))).isEqualTo(Outcome.SKIPPED);
        verify(events, never()).ready(any());
    }

    @Test void aVoiceMessageIsNormalisedUploadedUnderANewKeyAndTheRawUploadRemoved() throws IOException {
        FfmpegRunner ff = new FfmpegRunner(new MediaProperties());
        org.junit.jupiter.api.Assumptions.assumeTrue(ff.ffmpegAvailable() && ff.ffprobeAvailable(), "ffmpeg not installed");
        Path tmp = Files.createTempDirectory("proc-voice-");
        Path wav = tmp.resolve("tone.wav");
        assertThat(ff.run(List.of(ff.ffmpegBin(), "-nostdin", "-v", "error", "-f", "lavfi", "-i", "sine=frequency=440:duration=2", "-y", wav.toString()), 30).ok()).isTrue();
        byte[] audio = Files.readAllBytes(wav);

        ChatAttachmentProcessor real = new ChatAttachmentProcessor(store, props, storage, new FileSignatureInspector(), malware,
                new VoiceNormalizer(ff, props), mediaEvents, events, new SimpleMeterRegistry());
        objectIs(audio);
        ChatAttachment a = row(AttachmentKind.VOICE, "voice.wav", audio.length);
        when(store.find(id)).thenReturn(java.util.Optional.of(a));
        when(storage.putFile(any(Path.class), anyString(), anyString())).thenReturn("ok");

        assertThat(real.process(id)).isEqualTo(Outcome.READY);

        ArgumentCaptor<String> key = ArgumentCaptor.forClass(String.class);
        verify(storage).putFile(any(Path.class), key.capture(), eq("audio/mp4"));
        assertThat(key.getValue()).startsWith("chat/voice/").endsWith(id + ".m4a");
        ArgumentCaptor<byte[]> waveform = ArgumentCaptor.forClass(byte[].class);
        ArgumentCaptor<Integer> duration = ArgumentCaptor.forClass(Integer.class);
        verify(store).markReady(eq(id), eq(key.getValue()), eq("audio/mp4"), anyLong(), any(), duration.capture(), waveform.capture(), eq(false), eq("CLEAN"));
        assertThat(waveform.getValue()).hasSize(64);
        assertThat(duration.getValue()).isBetween(1900, 2100);
        verify(mediaEvents).publishDeleteAsset(a.assetId());                  // the raw upload is not kept
    }

    @Test void aWebRecordingThatIsReallyAVideoIsBlockedAsNotAudio() throws IOException {
        FfmpegRunner ff = new FfmpegRunner(new MediaProperties());
        org.junit.jupiter.api.Assumptions.assumeTrue(ff.ffmpegAvailable(), "ffmpeg not installed");
        Path tmp = Files.createTempDirectory("proc-voice2-");
        Path mp4 = tmp.resolve("v.mp4");
        org.junit.jupiter.api.Assumptions.assumeTrue(ff.run(List.of(ff.ffmpegBin(), "-nostdin", "-v", "error", "-f", "lavfi", "-i", "testsrc=duration=2:size=160x120:rate=10",
                "-f", "lavfi", "-i", "sine=duration=2", "-c:v", "libx264", "-pix_fmt", "yuv420p", "-c:a", "aac", "-shortest", "-y", mp4.toString()), 60).ok(), "libx264 missing");
        byte[] bytes = Files.readAllBytes(mp4);
        ChatAttachmentProcessor real = new ChatAttachmentProcessor(store, props, storage, new FileSignatureInspector(), malware,
                new VoiceNormalizer(ff, props), mediaEvents, events, new SimpleMeterRegistry());
        objectIs(bytes);
        when(store.find(id)).thenReturn(java.util.Optional.of(row(AttachmentKind.VOICE, "voice.mp4", bytes.length)));
        assertThat(real.process(id)).isEqualTo(Outcome.BLOCKED);
        verify(store).markBlocked(id, "VOICE_NOT_AUDIO", null);
    }
}
