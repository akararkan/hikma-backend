package ak.dev.nibras.app.chat.attachments;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;

import java.time.Instant;
import java.util.UUID;

/** Request / response shapes of {@code /api/v1/chat/uploads} and {@code /api/v1/chat/attachments}. */
public final class ChatAttachmentDtos {

    private ChatAttachmentDtos() {}

    public record DeclareRequest(
            @NotNull UUID conversationId,
            /** IMAGE | VIDEO | VOICE | AUDIO_FILE | FILE */
            @NotBlank @Size(max = 16) String kind,
            @NotBlank @Size(max = 300) String fileName,
            @Size(max = 128) String mime,
            @Positive long sizeBytes,
            /** Optional: the client's own measured voice length, used only for an early refusal. */
            Integer durationMs) {}

    public record DeclareResponse(
            UUID attachmentId, UUID sessionId, long chunkBytes, int totalChunks, Instant expiresAt,
            /** The sanitized name the server will use; show THIS, not the raw one. */
            String fileName,
            /** PUT raw bytes of chunk {index} (0-based) here; resumable, idempotent per index. */
            String chunkUrlTemplate,
            String completeUrl) {}

    public record SignedUrl(String url, Instant expiresAt, boolean downloadOnly, String fileName, String mime) {}
}
