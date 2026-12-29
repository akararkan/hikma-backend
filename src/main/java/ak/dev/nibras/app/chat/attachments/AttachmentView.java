package ak.dev.nibras.app.chat.attachments;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.time.Instant;
import java.util.Base64;
import java.util.UUID;

/**
 * What the API tells a client about an attachment. Never carries a storage key, a scan engine name or a hash —
 * only what a UI needs to draw state, progress and the final bubble.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record AttachmentView(
        UUID id, UUID conversationId, String kind, String state,
        String fileName, String mime, Long sizeBytes,
        Integer durationMs, String waveform, Boolean noSound,
        Integer width, Integer height, String blurhash,
        /** Stable machine code when FAILED / BLOCKED (e.g. FILE_INFECTED); the client localizes it. */
        String failCode,
        boolean downloadOnly,
        Instant createdAt, Instant readyAt) {

    public static AttachmentView of(ChatAttachment a) {
        return new AttachmentView(a.id(), a.conversationId(), a.kind().name(), a.state().name(),
                a.displayName(), a.mimeType(), a.sizeBytes() != null ? a.sizeBytes() : a.declaredSizeBytes(),
                a.durationMs(), a.waveform() == null ? null : Base64.getEncoder().encodeToString(a.waveform()),
                a.kind() == AttachmentKind.VOICE ? a.noSound() : null,
                a.width(), a.height(), a.blurhash(), a.failCode(), a.downloadOnly(),
                a.createdAt() == null ? null : a.createdAt().toInstant(), a.readyAt() == null ? null : a.readyAt().toInstant());
    }
}
