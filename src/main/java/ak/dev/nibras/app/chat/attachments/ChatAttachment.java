package ak.dev.nibras.app.chat.attachments;

import java.time.OffsetDateTime;
import java.util.UUID;

/** One row of {@code chat_attachments}. {@code waveform} is the raw 0..255 bytes (client gets them base64). */
public record ChatAttachment(
        UUID id, UUID uploaderId, UUID conversationId, Long messageId,
        AttachmentKind kind, AttachmentState state,
        String displayName, String mimeType, Long sizeBytes, long declaredSizeBytes, String sha256,
        String storageKey, String thumbnailKey, UUID assetId, UUID uploadSessionId,
        Integer durationMs, byte[] waveform, boolean noSound,
        Integer width, Integer height, String blurhash,
        String scanResult, String failCode, int attempts, boolean downloadOnly,
        OffsetDateTime createdAt, OffsetDateTime updatedAt, OffsetDateTime readyAt, OffsetDateTime deletedAt,
        boolean viewOnce, OffsetDateTime viewOnceExpiresAt) {

    /** Source-compatible constructor for call sites that predate the BF1 view-once columns. */
    public ChatAttachment(UUID id, UUID uploaderId, UUID conversationId, Long messageId,
                          AttachmentKind kind, AttachmentState state,
                          String displayName, String mimeType, Long sizeBytes, long declaredSizeBytes, String sha256,
                          String storageKey, String thumbnailKey, UUID assetId, UUID uploadSessionId,
                          Integer durationMs, byte[] waveform, boolean noSound,
                          Integer width, Integer height, String blurhash,
                          String scanResult, String failCode, int attempts, boolean downloadOnly,
                          OffsetDateTime createdAt, OffsetDateTime updatedAt, OffsetDateTime readyAt, OffsetDateTime deletedAt) {
        this(id, uploaderId, conversationId, messageId, kind, state, displayName, mimeType, sizeBytes, declaredSizeBytes,
                sha256, storageKey, thumbnailKey, assetId, uploadSessionId, durationMs, waveform, noSound, width, height,
                blurhash, scanResult, failCode, attempts, downloadOnly, createdAt, updatedAt, readyAt, deletedAt, false, null);
    }

    public boolean isOwnedBy(UUID userId) { return uploaderId.equals(userId); }

    /** Kinds a sender may send as view-once (spec §8 P2: photo or voice). */
    public static boolean viewOnceAllowed(AttachmentKind kind) {
        return kind == AttachmentKind.IMAGE || kind == AttachmentKind.VOICE;
    }
}
