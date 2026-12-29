package ak.dev.nibras.app.chat.attachments;

import ak.dev.nibras.app.chat.voice.VoiceException;
import ak.dev.nibras.app.chat.voice.VoiceNormalizer;
import ak.dev.nibras.app.common.exception.AppException;
import ak.dev.nibras.app.media.event.MediaEventPublisher;
import ak.dev.nibras.app.media.service.FileSignatureInspector;
import ak.dev.nibras.app.moderation.workflow.MalwareScanService;
import ak.dev.nibras.app.moderation.workflow.MalwareScanner;
import ak.dev.nibras.app.research.service.S3StorageService;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.HexFormat;
import java.util.UUID;

/**
 * Steps 03–06 of the attachment life cycle (spec §2.3): PROCESSING → READY | BLOCKED | FAILED.
 *
 * <ol>
 *   <li>fetch the stored object (size-capped) and hash it;</li>
 *   <li>decide allow / block from the BYTES ({@link ChatFileTypePolicy});</li>
 *   <li>inspect archives against zip-bomb limits ({@link ArchiveInspector});</li>
 *   <li>virus-scan every non-image file through the same engine the moderation workflow uses;</li>
 *   <li>voice: verify the real duration, normalise to m4a, build the waveform;</li>
 *   <li>mark READY and tell the sender.</li>
 * </ol>
 * Nothing is approved because a step could not run: an unreachable scanner leaves the row PROCESSING (retried by
 * the sweeper) and, after the configured attempts, FAILED — never READY.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class ChatAttachmentProcessor {

    public enum Outcome { READY, BLOCKED, FAILED, RETRY, SKIPPED }

    private final ChatAttachmentStore store;
    private final ChatMediaProperties props;
    private final S3StorageService storage;
    private final FileSignatureInspector inspector;
    private final MalwareScanService malware;
    private final VoiceNormalizer voice;
    private final MediaEventPublisher mediaEvents;
    private final ChatAttachmentEvents events;
    private final MeterRegistry meters;

    /** BF1: when the worker lane is on, jobs travel on RabbitMQ (claim, retry queues, DLQ) instead of this executor. */
    private ChatAttachmentLane lane;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setLane(@org.springframework.context.annotation.Lazy ChatAttachmentLane lane) { this.lane = lane; }

    @Async("taskExecutor")
    public void processAsync(UUID id) {
        try {
            if (lane != null && lane.dispatch(id)) return;     // the worker lane (or the sweeper) takes it from here
            process(id);                                       // lane off / broker down: in-process (the old path)
        } catch (RuntimeException e) { log.error("[CHAT-ATT] processing {} crashed: {}", id, e.toString()); }
    }

    public Outcome process(UUID id) {
        ChatAttachment a = store.find(id).orElse(null);
        if (a == null || a.state() != AttachmentState.PROCESSING) return Outcome.SKIPPED;
        if (a.storageKey() == null) return finish(a, fail(a, "CHAT_OBJECT_MISSING"));

        Path dir = null;
        try {
            dir = Files.createTempDirectory("chat-att-");
            Path file = dir.resolve("object.bin");

            // 1. fetch + hash (capped: a lying size is caught here, not trusted)
            long max = maxBytesFor(a.kind());
            String sha;
            try {
                sha = download(a.storageKey(), file, max);
            } catch (TooLarge e) {
                return finish(a, block(a, "CHAT_FILE_TOO_LARGE", null));
            } catch (AppException gone) {
                return finish(a, fail(a, "CHAT_OBJECT_MISSING"));
            }

            // 2. type policy from the bytes
            String ext = FileNameSanitizer.sanitize(a.displayName(), props.getLimits().getFileNameMaxChars()).extension();
            byte[] header = readHeader(file);
            ChatFileTypePolicy.Decision d = ChatFileTypePolicy.decide(a.kind(), ext, header, inspector);
            if (!d.allowed()) return finish(a, block(a, d.code(), null));

            // 3. archives
            if (d.isArchive()) {
                String bad = "gzip".equals(d.detected())
                        ? inspectGzip(file) : ArchiveInspector.inspectZip(file, props.getAttachments().getArchive());
                if (bad != null) return finish(a, block(a, bad, null));
            }

            // 4. malware
            String scanResult = "SKIPPED_IMAGE";
            if (a.kind().needsMalwareScan()) {
                if (!malware.enabled()) {
                    if (props.getAttachments().isRequireMalwareScan()) return finish(a, retryOrFail(a, "SCAN_UNAVAILABLE"));
                    scanResult = "DISABLED";
                } else {
                    try (InputStream in = Files.newInputStream(file)) {
                        MalwareScanner.Result r = malware.scan(in);
                        if (!r.clean()) return finish(a, block(a, "FILE_INFECTED", "INFECTED"));
                        scanResult = "CLEAN";
                    } catch (IOException e) {
                        return finish(a, retryOrFail(a, "SCAN_UNAVAILABLE"));      // not scanned ≠ clean
                    }
                }
            }

            // 5. voice
            String key = a.storageKey();
            String mime = a.mimeType();
            long size = a.sizeBytes() == null ? Files.size(file) : a.sizeBytes();
            Integer durationMs = a.durationMs();
            byte[] waveform = null;
            boolean noSound = false;
            if (a.kind() == AttachmentKind.VOICE) {
                ChatFeature.VOICE.require(props);
                VoiceNormalizer.Normalized n = voice.normalize(file, dir);
                String newKey = "chat/voice/%s/%02d/%s.m4a".formatted(LocalDate.now(ZoneOffset.UTC).getYear(),
                        LocalDate.now(ZoneOffset.UTC).getMonthValue(), a.id());
                storage.putFile(n.file(), newKey, "audio/mp4");
                sha = sha256(n.file());
                removeObjects(a);                                   // the raw upload is not kept once normalised
                key = newKey; mime = "audio/mp4"; size = n.sizeBytes();
                durationMs = n.durationMs(); waveform = n.waveform(); noSound = n.noSound();
            }

            // 6. ready
            if (!store.markReady(a.id(), key, mime, size, sha, durationMs, waveform, noSound, scanResult)) return Outcome.SKIPPED;
            meters.counter("chat.attachment", "state", "READY", "kind", a.kind().name()).increment();
            store.find(id).ifPresent(events::ready);
            return Outcome.READY;
        } catch (VoiceException ve) {
            if (ve.code().equals(VoiceException.NOT_AUDIO)) return finish(a, block(a, ve.code(), null));
            if (ve.permanent()) return finish(a, fail(a, ve.code()));
            return finish(a, retryOrFail(a, ve.code()));
        } catch (IOException | RuntimeException e) {
            log.warn("[CHAT-ATT] {} processing error: {}", id, e.toString());
            return finish(a, retryOrFail(a, "PROCESSING_ERROR"));
        } finally {
            cleanup(dir);
        }
    }

    // ── outcomes ────────────────────────────────────────────────────────────

    private Outcome block(ChatAttachment a, String code, String scan) {
        if (store.markBlocked(a.id(), code, scan)) {
            removeObjects(a);
            meters.counter("chat.attachment", "state", "BLOCKED", "code", code).increment();
        }
        return Outcome.BLOCKED;
    }

    private Outcome fail(ChatAttachment a, String code) {
        if (store.markFailed(a.id(), code)) meters.counter("chat.attachment", "state", "FAILED", "code", code).increment();
        return Outcome.FAILED;
    }

    /** Transient trouble: stay PROCESSING for the sweeper until attempts are used up, then FAILED. */
    private Outcome retryOrFail(ChatAttachment a, String code) {
        int attempts = store.bumpAttempts(a.id());
        if (attempts >= props.getAttachments().getProcessingMaxAttempts()) return fail(a, code);
        return Outcome.RETRY;
    }

    private Outcome finish(ChatAttachment a, Outcome o) {
        if (o == Outcome.BLOCKED || o == Outcome.FAILED) store.find(a.id()).ifPresent(events::updated);
        return o;
    }

    private void removeObjects(ChatAttachment a) {
        try {
            if (a.assetId() != null) mediaEvents.publishDeleteAsset(a.assetId());
            else if (a.storageKey() != null) storage.delete(a.storageKey());
        } catch (RuntimeException e) {
            log.warn("[CHAT-ATT] could not remove object of {}: {}", a.id(), e.toString());
        }
    }

    // ── helpers ─────────────────────────────────────────────────────────────

    private long maxBytesFor(AttachmentKind kind) {
        ChatMediaProperties.Limits l = props.getLimits();
        return switch (kind) {
            case IMAGE -> l.getPhotoMaxBytes();
            case VIDEO -> l.getVideoMaxBytes();
            case VOICE -> l.getFileMaxBytes();
            case AUDIO_FILE -> l.getAudioFileMaxBytes();
            case FILE -> l.getFileMaxBytes();
        };
    }

    private static final class TooLarge extends IOException {}

    private String download(String key, Path target, long maxBytes) throws IOException {
        MessageDigest md = newDigest();
        S3StorageService.S3ObjectStream obj = storage.getObject(key);
        try (InputStream raw = obj.inputStream(); DigestInputStream in = new DigestInputStream(raw, md);
             var out = Files.newOutputStream(target)) {
            byte[] buf = new byte[64 * 1024];
            long total = 0;
            int n;
            while ((n = in.read(buf)) > 0) {
                total += n;
                if (total > maxBytes) throw new TooLarge();
                out.write(buf, 0, n);
            }
        }
        return HexFormat.of().formatHex(md.digest());
    }

    private static String sha256(Path f) throws IOException {
        MessageDigest md = newDigest();
        try (InputStream in = new DigestInputStream(Files.newInputStream(f), md)) { in.transferTo(java.io.OutputStream.nullOutputStream()); }
        return HexFormat.of().formatHex(md.digest());
    }

    private static MessageDigest newDigest() {
        try { return MessageDigest.getInstance("SHA-256"); }
        catch (java.security.NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }

    private static byte[] readHeader(Path f) throws IOException {
        try (InputStream in = Files.newInputStream(f)) { return in.readNBytes(4096); }
    }

    private String inspectGzip(Path f) {
        try (InputStream in = Files.newInputStream(f)) { return ArchiveInspector.inspectGzip(in, props.getAttachments().getArchive()); }
        catch (IOException e) { return ArchiveInspector.CORRUPT; }
    }

    private static void cleanup(Path dir) {
        if (dir == null) return;
        try (var s = Files.walk(dir)) {
            s.sorted(java.util.Comparator.reverseOrder()).forEach(p -> { try { Files.deleteIfExists(p); } catch (IOException ignored) { /* best effort */ } });
        } catch (IOException ignored) { /* best effort */ }
    }
}
